package com.couponrush.webchat.room;

import com.couponrush.webchat.auth.WebChatUser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionConnectedEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 10-3c 채팅 업무 지표 — "채팅이 얼마나 쓰이고, 어디서 막히나". Prometheus 이름:
 * <ul>
 *   <li>{@code web_chat_connections{kind}} — 지금 열린 STOMP 연결 수 (member = 티켓으로 로그인한 연결, anonymous = 읽기만).
 *       <b>서버마다 따로</b> 세므로 여러 대면 합(sum)이 전체 접속자</li>
 *   <li>{@code web_chat_connection_rejections_total{reason}} — ERROR 프레임으로 연결을 끊은 수
 *       (unauthorized = 티켓 없음·만료·재사용, forbidden_destination = 허용 안 된 주소, login_required = 비로그인 보내기, error = 처리 오류)</li>
 *   <li>{@code web_chat_messages_sent_total} — 방에 발행까지 성공한 메시지 (받은 서버가 1번)</li>
 *   <li>{@code web_chat_send_rejections_total{reason}} — 연결은 두고 메시지만 거절한 수 (rate_limited = 도배 한도, empty_message,
 *       message_too_long, invalid_message = 형식 오류, unavailable = Redis 장애)</li>
 *   <li>{@code web_chat_messages_relayed_total} — Redis 에서 받아 이 서버의 방에 넘긴 메시지. 서버가 N 대면 보낸 수 × N 이 정상</li>
 *   <li>{@code web_chat_relay_dropped_total} — 읽을 수 없어 버린 전달 메시지 (배포 중 형식 차이 등)</li>
 * </ul>
 * 저장 지표(web_chat_history_*)는 {@link WebChatHistoryWriter} 가 직접 낸다.
 * <p>
 * <b>이벤트(방) ID·회원 ID 는 태그에 넣지 않는다</b> — 방·회원마다 시계열이 생겨 이벤트가 늘수록 Prometheus 가 무거워진다.
 * 방별 숫자가 필요하면 지표가 아니라 조회 API·통계 배치로. 모든 카운터는 기동 때 0으로 미리 만든다 (10-3a 와 같은 규칙).
 */
@Component
public class WebChatMetrics {

    /** 연결 종류 — Prometheus 태그 값은 소문자 */
    enum Kind { MEMBER, ANONYMOUS }

    static final List<WebChatErrorCode> CONNECTION_REJECTIONS = List.of(
            WebChatErrorCode.WEB_CHAT_UNAUTHORIZED, WebChatErrorCode.WEB_CHAT_FORBIDDEN_DESTINATION,
            WebChatErrorCode.WEB_CHAT_LOGIN_REQUIRED, WebChatErrorCode.WEB_CHAT_ERROR);
    static final List<WebChatErrorCode> SEND_REJECTIONS = List.of(
            WebChatErrorCode.WEB_CHAT_RATE_LIMITED, WebChatErrorCode.WEB_CHAT_EMPTY_MESSAGE,
            WebChatErrorCode.WEB_CHAT_MESSAGE_TOO_LONG, WebChatErrorCode.WEB_CHAT_INVALID_MESSAGE,
            WebChatErrorCode.WEB_CHAT_UNAVAILABLE, WebChatErrorCode.WEB_CHAT_LOGIN_REQUIRED);

    /**
     * 열린 연결: 세션 ID → 종류. 개수만 세지 않고 세션별로 두는 이유 — Spring 은 같은 세션의 끊김 이벤트를
     * 두 번 낼 수 있어(SessionDisconnectEvent 문서) 단순 -1 이면 음수로 틀어진다. 지우기는 한 번만 성공한다
     */
    private final Map<String, Kind> openSessions = new ConcurrentHashMap<>();
    private final Map<WebChatErrorCode, Counter> connectionRejections = new EnumMap<>(WebChatErrorCode.class);
    private final Map<WebChatErrorCode, Counter> sendRejections = new EnumMap<>(WebChatErrorCode.class);
    private final Counter sent;
    private final Counter relayed;
    private final Counter relayDropped;

    public WebChatMetrics(MeterRegistry registry) {
        for (Kind kind : Kind.values()) {
            // 게이지는 Prometheus 가 긁을 때 세션 맵을 센다 (연결은 많아야 수천 — 셀 때 비용 무시할 만함)
            Gauge.builder("web.chat.connections", openSessions, sessions -> count(sessions, kind))
                    .description("지금 열린 채팅 STOMP 연결 (이 서버)")
                    .tag("kind", tag(kind))
                    .register(registry);
        }
        CONNECTION_REJECTIONS.forEach(code -> connectionRejections.put(code, Counter.builder("web.chat.connection.rejections")
                .description("ERROR 프레임으로 연결을 끊은 수 (사유별)")
                .tag("reason", reasonTag(code))
                .register(registry)));
        SEND_REJECTIONS.forEach(code -> sendRejections.put(code, Counter.builder("web.chat.send.rejections")
                .description("연결은 유지하고 메시지만 거절한 수 (사유별)")
                .tag("reason", reasonTag(code))
                .register(registry)));
        sent = Counter.builder("web.chat.messages.sent")
                .description("방에 발행까지 성공한 메시지 (받은 서버가 1번)")
                .register(registry);
        relayed = Counter.builder("web.chat.messages.relayed")
                .description("Redis 에서 받아 이 서버의 방에 넘긴 메시지 (서버 N 대면 보낸 수 × N)")
                .register(registry);
        relayDropped = Counter.builder("web.chat.relay.dropped")
                .description("읽을 수 없어 버린 서버 간 전달 메시지")
                .register(registry);
    }

    /** CONNECTED 를 보낸 뒤 (= 연결 성공). 사용자는 입구 검사가 티켓으로 정한 값 */
    @EventListener
    void onConnected(SessionConnectedEvent event) {
        String sessionId = event.getMessage().getHeaders().get("simpSessionId", String.class);
        if (sessionId != null) {
            openSessions.put(sessionId, event.getUser() instanceof WebChatUser ? Kind.MEMBER : Kind.ANONYMOUS);
        }
    }

    /** 끊김 (정상 종료·네트워크·ERROR 프레임 뒤 모두). 같은 세션이 두 번 와도 한 번만 빠진다 */
    @EventListener
    void onDisconnected(SessionDisconnectEvent event) {
        openSessions.remove(event.getSessionId());
    }

    public void connectionRejected(WebChatErrorCode code) {
        Counter counter = connectionRejections.get(code);
        if (counter != null) {
            counter.increment();
        }
    }

    void sendRejected(WebChatErrorCode code) {
        Counter counter = sendRejections.get(code);
        if (counter != null) {
            counter.increment();
        }
    }

    void sent() {
        sent.increment();
    }

    void relayed() {
        relayed.increment();
    }

    void relayDropped() {
        relayDropped.increment();
    }

    private static double count(Map<String, Kind> sessions, Kind kind) {
        return sessions.values().stream().filter(kind::equals).count();
    }

    /** WEB_CHAT_RATE_LIMITED → rate_limited (접두사는 모든 값에 같아서 뺀다) */
    private static String reasonTag(WebChatErrorCode code) {
        return code.name().replaceFirst("^WEB_CHAT_", "").toLowerCase(Locale.ROOT);
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
