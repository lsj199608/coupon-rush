package com.couponrush.llmservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 10-1 관리 포트 분리 검증 (coupon-api ManagementPortTest 와 같은 규칙).
 * 지표·전체 상태는 관리 포트(운영 9081)에만, Kubernetes probe(/livez, /readyz)는 서비스 포트(운영 8081)에.
 * 실제 서버를 띄운다(RANDOM_PORT — 두 포트 모두 임의 번호라 실행 중인 bootRun 과 안 겹친다).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
// 테스트에서는 Spring Boot 가 지표 내보내기를 기본으로 꺼 둔다 → 이 테스트에서만 켠다 (tracing 은 이 프로젝트에 없음)
@AutoConfigureObservability(tracing = false)
class ManagementPortTest {

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort int serverPort;
    @LocalManagementPort int managementPort;

    @Test
    void 관리_포트는_서비스_포트와_따로_뜬다() {
        assertThat(managementPort).isPositive().isNotEqualTo(serverPort);
    }

    @Test
    void 관리_포트의_prometheus_는_지표를_내놓고_앱_이름_태그가_붙는다() throws Exception {
        HttpResponse<String> response = get(managementPort, "/actuator/prometheus");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("jvm_memory_used_bytes")
                .contains("application=\"llm-service\"");
    }

    @Test
    void LLM_업무_지표가_Prometheus_이름으로_나온다() throws Exception {
        // 10-3b: 기동 때 0 으로 미리 만든 카운터와 게이지 — 대시보드 쿼리가 이 이름을 쓴다
        String metrics = get(managementPort, "/actuator/prometheus").body();

        assertThat(metrics)
                .containsPattern("llm_requests_processed_total\\{[^}]*outcome=\"cached\"[^}]*type=\"event_search\"")
                .containsPattern("llm_tokens_total\\{[^}]*direction=\"input\"")
                .contains("llm_call_seconds_bucket")                       // 히스토그램 → p95
                .contains("llm_budget_used_tokens")
                .contains("llm_budget_daily_tokens")
                .containsPattern("llm_chatbot_tool_calls_total\\{[^}]*tool=\"get_my_coupons\"");
    }

    @Test
    void 관리_포트의_health_는_Redis_를_포함한_전체_상태다() throws Exception {
        HttpResponse<String> response = get(managementPort, "/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"").contains("\"redis\"");
    }

    @Test
    void 서비스_포트에는_actuator_가_없고_probe_경로만_있다() throws Exception {
        // 이 앱엔 보안 설정이 없어서 없는 주소는 그대로 404
        assertThat(get(serverPort, "/actuator/prometheus").statusCode()).isEqualTo(404);
        assertThat(get(serverPort, "/actuator/health").statusCode()).isEqualTo(404);
        assertThat(get(serverPort, "/livez").statusCode()).isEqualTo(200);
        assertThat(get(serverPort, "/readyz").statusCode()).isEqualTo(200);
    }

    @Test
    void 노출_목록에_없는_엔드포인트는_관리_포트에서도_열리지_않는다() throws Exception {
        // env 는 LLM_API_KEY 같은 설정값이 나가는 엔드포인트 — include 목록(health, prometheus)에 없으므로 404
        assertThat(get(managementPort, "/actuator/env").statusCode()).isEqualTo(404);
        assertThat(get(managementPort, "/actuator/heapdump").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
