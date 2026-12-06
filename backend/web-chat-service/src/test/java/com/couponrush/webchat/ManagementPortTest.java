package com.couponrush.webchat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 10-1 관리 포트 분리 검증 (coupon-api ManagementPortTest 와 같은 규칙).
 * 지표·전체 상태는 관리 포트(운영 9083)에만, Kubernetes probe(/livez, /readyz)는 서비스 포트(운영 8083)에.
 * @WebChatIntegrationTest 가 이미 실제 서버(RANDOM_PORT)라 그대로 쓴다 — 지표만 켜므로 컨텍스트는 다른 테스트와 따로 하나 더 뜬다.
 */
@WebChatIntegrationTest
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
                // web_chat 데이터베이스 커넥션 풀. 이 테스트 환경에서는 hikaricp_* 가 안 나오고 일반 jdbc_connections_max/min 만 나온다.
                // 실제 bootRun 에서는 hikaricp_connections_active·pending 이 정상으로 나온다(10-2 에서 확인) — 테스트 환경만의 차이라 여기선 공통 이름만 본다
                .contains("jdbc_connections_max")
                .contains("application=\"web-chat-service\"");
    }

    @Test
    void 채팅_업무_지표가_Prometheus_이름으로_나온다() throws Exception {
        // 10-3c: 기동 때 0 으로 미리 만든 지표라 채팅을 한 번도 안 해도 나온다. 대시보드 쿼리가 이 이름을 쓴다
        String metrics = get(managementPort, "/actuator/prometheus").body();

        assertThat(metrics)
                .containsPattern("web_chat_connections\\{[^}]*kind=\"member\"")
                .containsPattern("web_chat_connection_rejections_total\\{[^}]*reason=\"unauthorized\"")
                .contains("web_chat_messages_sent_total")
                .containsPattern("web_chat_send_rejections_total\\{[^}]*reason=\"rate_limited\"")
                .contains("web_chat_messages_relayed_total")
                .contains("web_chat_relay_dropped_total")
                .contains("web_chat_history_saved_total")
                .contains("web_chat_history_failed_attempts_total")
                .containsPattern("web_chat_history_dropped_total\\{[^}]*reason=\"gave_up\"")
                .contains("web_chat_history_queue_size");
    }

    @Test
    void 관리_포트의_health_는_UP_이다() throws Exception {
        HttpResponse<String> response = get(managementPort, "/actuator/health");

        // 이 앱은 원래부터 show-components 설정이 없어 db·redis 세부 항목은 안 보인다(전체 UP/DOWN 만) — 10-1에서 바꾸지 않음
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void 서비스_포트에는_actuator_가_없고_probe_경로만_있다() throws Exception {
        assertThat(get(serverPort, "/actuator/prometheus").statusCode()).isEqualTo(404);
        assertThat(get(serverPort, "/actuator/health").statusCode()).isEqualTo(404);
        assertThat(get(serverPort, "/livez").statusCode()).isEqualTo(200);
        assertThat(get(serverPort, "/readyz").statusCode()).isEqualTo(200);
    }

    @Test
    void 노출_목록에_없는_엔드포인트는_관리_포트에서도_열리지_않는다() throws Exception {
        // env 는 WEB_CHAT_DB_PASSWORD 같은 설정값이 나가는 엔드포인트 — include 목록에 없으므로 404
        assertThat(get(managementPort, "/actuator/env").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
