package com.couponrush.global;

import com.couponrush.TestcontainersConfiguration;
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
 * 10-1 관리 포트 분리 검증 — 지표(/actuator/prometheus)와 전체 상태(/actuator/health)는 관리 포트에만,
 * Kubernetes probe(/livez, /readyz)는 서비스 포트에 있는지.
 *
 * 왜 @IntegrationTest 를 안 쓰나: 그쪽은 MockMvc(가짜 웹 환경)라 실제 포트가 없고, 관리 포트는 "진짜 서버가 두 개 뜨는지"가 핵심이다.
 * 그래서 실제 Tomcat 을 띄운다(RANDOM_PORT — 서비스 포트·관리 포트 모두 임의 번호가 되어 실행 중인 bootRun 과 안 겹친다).
 * 설정이 달라 컨텍스트를 따로 하나 더 만든다(이 테스트만의 비용).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // @IntegrationTest 와 같은 더미 비밀값 (앱이 기동하는 데 필요한 것만)
        "KAKAO_CLIENT_ID=test-kakao-client-id",
        "KAKAO_CLIENT_SECRET=test-kakao-client-secret",
        "NAVER_CLIENT_ID=test-naver-client-id",
        "NAVER_CLIENT_SECRET=test-naver-client-secret",
        "GOOGLE_CLIENT_ID=test-google-client-id",
        "GOOGLE_CLIENT_SECRET=test-google-client-secret",
        "JWT_SECRET=test-jwt-secret-key-must-be-at-least-32-bytes",
        "FRONTEND_OAUTH2_REDIRECT_URI=http://localhost:5173/oauth/callback",
        "INTERNAL_API_TOKEN=test-internal-token",
        "app.coupon.reconcile.enabled=false",
        "app.llm.timeout-sweep.enabled=false"
})
@Import(TestcontainersConfiguration.class)
// 테스트에서는 Spring Boot 가 지표 내보내기를 기본으로 꺼 둔다(테스트끼리 지표가 섞이지 않게) → /actuator/prometheus 가 아예 없다.
// 이 테스트는 바로 그걸 확인하는 테스트라 켠다. tracing 은 이 프로젝트에 없으니 metrics 만
@AutoConfigureObservability(tracing = false)
class ManagementPortTest {

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort int serverPort;          // 사용자 요청이 오는 포트 (운영 8080)
    @LocalManagementPort int managementPort;  // actuator 포트 (운영 9080)

    @Test
    void 관리_포트는_서비스_포트와_따로_뜬다() {
        assertThat(managementPort).isPositive().isNotEqualTo(serverPort);
    }

    @Test
    void 관리_포트의_prometheus_는_토큰_없이_지표를_내놓고_앱_이름_태그가_붙는다() throws Exception {
        HttpResponse<String> response = get(managementPort, "/actuator/prometheus");

        assertThat(response.statusCode()).isEqualTo(200);
        // Prometheus 텍스트 형식 (Content-Type text/plain; version=0.0.4 또는 openmetrics)
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith("text/plain"));
        assertThat(response.body())
                .contains("jvm_memory_used_bytes")             // JVM — 자동
                .contains("hikaricp_connections")              // DB 커넥션 풀 — 자동
                .contains("application=\"coupon-api\"");       // application.yml management.metrics.tags
    }

    @Test
    void HTTP_요청_시간은_히스토그램_버킷으로도_나온다() throws Exception {
        // 10-2: application.yml percentiles-histogram — 이 버킷(le 라벨)이 있어야 Grafana 에서 p95 를 계산할 수 있다
        assertThat(get(serverPort, "/api/coupons").statusCode()).isEqualTo(200);   // 공개 목록 한 번 → 지표가 생긴다

        String metrics = get(managementPort, "/actuator/prometheus").body();

        assertThat(metrics).containsPattern("http_server_requests_seconds_bucket\\{[^}]*uri=\"/api/coupons\"[^}]*le=\"");
    }

    @Test
    void 발급_업무_지표가_Prometheus_이름으로_나온다() throws Exception {
        // 10-3a: 기동 때 미리 만들어 둔 카운터라 발급을 한 번도 안 해도 0 으로 나온다. 대시보드 쿼리가 이 이름을 쓴다
        String metrics = get(managementPort, "/actuator/prometheus").body();

        assertThat(metrics)
                .containsPattern("coupon_issue_decisions_total\\{[^}]*result=\"sold_out\"")
                .contains("coupon_issue_publish_failures_total")
                .containsPattern("coupon_issue_results_total\\{[^}]*reason=\"RETRY_EXHAUSTED\"[^}]*status=\"FAILED\"")
                .contains("coupon_issue_completion_seconds_bucket")      // 히스토그램 → p95
                .contains("coupon_issue_consumer_dlt_published_total");
    }

    @Test
    void LLM_검색_업무_지표가_Prometheus_이름으로_나온다() throws Exception {
        // 10-3b: coupon-api 쪽 LLM 지표(접수 거절·끝난 상태·늦은 결과)와 검색 접수 지표 — 모두 기동 때 0 으로 미리 있다
        String metrics = get(managementPort, "/actuator/prometheus").body();

        assertThat(metrics)
                .containsPattern("llm_requests_rejected_total\\{[^}]*reason=\"budget_exceeded\"[^}]*type=\"chatbot\"")
                .containsPattern("llm_requests_finished_total\\{[^}]*reason=\"TIMEOUT\"[^}]*status=\"failed\"[^}]*type=\"event_search\"")
                .containsPattern("llm_results_late_total\\{[^}]*type=\"event_copy\"")
                .containsPattern("event_search_requests_total\\{[^}]*path=\"keyword\"[^}]*reason=\"RATE_LIMITED\"");
    }

    @Test
    void 관리_포트의_health_는_DB_Redis_를_포함한_전체_상태다() throws Exception {
        HttpResponse<String> response = get(managementPort, "/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"").contains("\"db\"").contains("\"redis\"");
    }

    @Test
    void 서비스_포트에는_actuator_가_없다() throws Exception {
        // 엔드포인트 자체가 관리 포트에만 있다 → 서비스 포트에서는 "없는 주소". 없는 주소는 Spring 이 /error 로 넘기고,
        // /error 는 로그인이 필요한 경로라 비로그인 요청에는 401 이 나간다(다른 없는 주소와 같은 응답).
        // 중요한 건 숫자가 아니라 "지표·상태가 새지 않는다" 는 것 — 게이트웨이 경로 규칙과 무관하게 안전
        for (String path : new String[]{"/actuator/prometheus", "/actuator/health"}) {
            HttpResponse<String> response = get(serverPort, path);
            assertThat(response.statusCode()).as(path).isIn(401, 404);
            assertThat(response.body()).as(path).doesNotContain("jvm_memory").doesNotContain("\"redis\"");
        }
    }

    @Test
    void 서비스_포트의_probe_경로는_토큰_없이_UP_이다() throws Exception {
        HttpResponse<String> liveness = get(serverPort, "/livez");
        HttpResponse<String> readiness = get(serverPort, "/readyz");

        assertThat(liveness.statusCode()).isEqualTo(200);
        assertThat(liveness.body()).contains("\"status\":\"UP\"");
        assertThat(readiness.statusCode()).isEqualTo(200);
        assertThat(readiness.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void 노출_목록에_없는_엔드포인트는_관리_포트에서도_열리지_않는다() throws Exception {
        // env·heapdump 는 설정값·메모리 내용이 그대로 나가는 엔드포인트 — include 목록(health, prometheus)에 없으므로 "없는 주소"
        // (위와 같은 이유로 비로그인에는 /error 의 401 이 나간다)
        for (String path : new String[]{"/actuator/env", "/actuator/heapdump"}) {
            HttpResponse<String> response = get(managementPort, path);
            assertThat(response.statusCode()).as(path).isIn(401, 404);
            assertThat(response.body()).as(path).doesNotContain("JWT_SECRET").doesNotContain("propertySources");
        }
    }

    private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
