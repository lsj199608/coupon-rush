# 이벤트 채팅 (WebSocket, web-chat-service)

화면 쪽은 [frontend.md](frontend.md)의 "이벤트 채팅".

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## WebSocket 채팅 계획 (D, 2026-11-18 수립 — 미구현)
```
[브라우저] ① POST /api/web-chat/tickets (로그인) ─▶ coupon-api: 1회용 티켓(30초) Redis 저장
           ② ws /ws/web-chat + STOMP CONNECT(ticket) ─▶ web-chat-service: 티켓 확인·삭제 → 사용자 확정
           ③ SUBSCRIBE /topic/events/{id}, SEND /app/events/{id}/chat
                web-chat-service ─ Redis pub/sub ─ web-chat-service(다른 인스턴스)
```
- **별도 서비스(web-chat-service)**: WebSocket은 연결을 오래 쥔다 → 선착순 오픈 순간 coupon-api의 스레드·메모리를 쓰지 않게 분리 (llm-service·mcp-server와 같은 원칙).
- **티켓 인증**: 브라우저 WebSocket은 Authorization 헤더를 못 붙이고, URL에 토큰을 싣지 않는 규칙 → 짧은 1회용 티켓을 첫 STOMP 프레임으로.
  티켓은 coupon-api가 발급하므로 web-chat-service는 JWT 비밀키를 모른다 (비밀값을 여러 서비스에 나누지 않음).
- **브로커**: 서버 안은 STOMP 단순 브로커, 서버 간은 Redis pub/sub을 직접 연결 — RabbitMQ 릴레이를 쓰면 scale-out 문제가 숨겨지므로 학습 목적상 직접 다룬다.
- 보호: 메시지 크기 상한, 사용자별 도배 제한, 느린 클라이언트(전송 버퍼·시간 제한), 보낸 사람은 서버가 채움. 발급 기능과 무관(조회·대화만).
- 챗봇(C)과 구분: 챗봇은 서버 → 브라우저 한 방향 푸시라 SSE가 더 단순하다. WebSocket은 사람끼리 양방향 대화에 쓴다.

## 채팅 서버 (7단계 D1) — backend/web-chat-service, com.couponrush.webchat, 포트 8083
```
ws /ws/web-chat (STOMP, SockJS 없음) ─▶ StompInboundGuard(입구 검사) ─┬ /app/events/{id}/chat → WebChatController → WebChatService → WebChatMessagePublisher → /topic/events/{id}
                                                                      └ SUBSCRIBE → 단순 브로커
```
| 주소 | 누가 | 내용 |
|---|---|---|
| SUBSCRIBE `/topic/events/{id}` | 누구나 (이벤트 페이지가 공개) | `WebChatMessage(messageId, eventId, senderId, senderNickname, content, sentAt)` |
| SEND `/app/events/{id}/chat` | 로그인 연결만 | 바디 `{"content"}`만 읽음 — senderId 등 다른 필드는 무시(보낸 사람·시각·ID는 서버가 채움) |
| SUBSCRIBE `/user/queue/errors` | 로그인 연결 | 내 메시지 거절 `{"code","message"}` (보낸 세션에만, broadcast=false) |
- 패키지: auth/(WebChatUser = Principal, WebChatTicketAuthenticator(D2), StompInboundGuard), room/(WebChatController·WebChatService·메시지·도배 제한·발행, D6 저장·지난 대화 WebChatHistory*·WebChatMessageRepository), config/.
  (지난 대화를 room/ 에 둔 이유: 서비스가 저장 대기열을, 저장이 메시지를 서로 써서 패키지를 나누면 순환 의존)
  계층: WebChatController = STOMP 입구(로그인 연결 확인 + 거절을 /user/queue/errors로), WebChatService = 도배 제한 → 본문 규칙(공백·500자) → 메시지 만들기 → 발행
  (STOMP를 몰라 연결 없이 단위 테스트 — WebChatServiceTest). WebChatSendRequest는 값만(검사는 서비스).
- 보내기 주소 `/app/events/{id}/chat`의 chat은 그대로 둠 — /ws/web-chat 안에서만 쓰는 동작 이름이라 챗봇과 섞이지 않는다.
- **거절 두 종류**: 정상 화면이 보내지 않는 요청(허용 목록 밖 주소 구독·보내기, /topic 직접 SEND, 비로그인 SEND)은 ERROR 프레임(message 헤더 = 코드) + 연결 종료 /
  메시지 내용(WEB_CHAT_EMPTY_MESSAGE·WEB_CHAT_MESSAGE_TOO_LONG·WEB_CHAT_INVALID_MESSAGE)·도배(WEB_CHAT_RATE_LIMITED)는 /user/queue/errors, 연결 유지. 코드 접두사 WEB_CHAT_(챗봇 CHATBOT_*와 구분).
- **/topic 직접 SEND 금지가 핵심**: 단순 브로커는 클라이언트가 /topic에 보낸 SEND를 그대로 뿌려서, 막지 않으면 컨트롤러(보낸 사람 채우기·검사)를 건너뛴 사칭이 된다.
  주소는 WebChatDestinations의 정규식(이벤트 ID 1~18자리)만.
- **순서**: preserveReceiveOrder(같은 연결의 프레임 순서대로 처리) + preservePublishOrder(한 연결로 가는 메시지 순서 유지). 연결끼리는 병렬.
  ⚠ preserveReceiveOrder에서는 Spring(OrderedMessageChannelDecorator)이 **인터셉터 예외를 로그만 남기고 삼킨다** → ERROR 프레임이 안 나감.
  그래서 입구 검사는 예외를 던지지 않고 clientOutboundChannel로 ERROR 프레임을 직접 보낸 뒤 null(프레임 버림)을 반환한다 (Spring이 ERROR를 보낸 뒤 연결을 닫음).
  ⚠ preservePublishOrder에서 **세션이 여러 개인 회원에게 convertAndSendToUser**(broadcast)를 하면 "Expected mutable SimpMessageHeaderAccessor"로 실패한다
  (Spring 6.2.19에서 확인). 지금은 broadcast=false만 써서 해당 없음 — 회원의 모든 탭에 보내야 하면 세션별로 보내거나 이 설정을 다시 볼 것.
- 도배 제한(WebChatRateLimiter): 회원 기준(탭 합산), 최근 10초 5개(app.web-chat.rate-limit.*), 한도로 거절된 시도는 세지 않음, 내용 검사보다 먼저 셈(잘못된 메시지 연타도 한도 안).
  형식 오류(JSON 아님)는 컨트롤러 인자 변환에서 나서 세지 않는다. D3부터 Redis(아래 "서버 간 전달 (D3)"의 도배 제한) — D1의 메모리 장부·정리 스케줄러(@Scheduled, @EnableScheduling)는 없앰.
- 보호: Origin 허용 목록(app.web-chat.allowed-origins, 위반 403 — Origin 없는 비브라우저 클라이언트는 대상 아님), 프레임 8KB(넘으면 연결 종료),
  보낼 버퍼 512KB·10초(느린 클라이언트 끊기), 하트비트 10초(브로커 스케줄러는 messageBrokerTaskScheduler를 @Lazy로 받음).
- 이벤트가 실제로 있는지는 확인하지 않는다(이벤트는 coupon-api 데이터) — 없는 이벤트 방은 빈 방일 뿐. 필요하면 D2 티켓 발급 때 coupon-api가 확인.
- 인증: D1은 전원 비로그인(헤더로 회원 ID를 받는 개발용 인증은 두지 않음 — 켜진 채 배포되면 사칭) → D2 티켓 (아래 메모).
  WebChatMessagePublisher는 전달 방식의 경계 — D1은 이 서버 브로커로 바로, D3부터 RedisWebChatMessagePublisher(아래 "서버 간 전달 (D3)").
- 테스트 WebChatRoomTest: WebSocketStompClient로 실제 연결, 회원은 실제 티켓(테스트가 Redis(Testcontainers)에 넣음)으로. 방 구독 확인은 서버 SimpMessagingTemplate로
  표시용 메시지(probe)를 받을 때까지, 오류 큐 구독 확인은 같은 연결로 형식 오류 하나를 보내 그 거절을 받는 것으로(순서 보장 덕분).
  "안 받음"은 거절 응답을 받은 시점에 확인(거절은 브로커 전에 끝남) — sleep은 "다른 탭에 안 감" 300ms 하나뿐. 테스트마다 새 회원 ID(도배 상태가 컨텍스트에 남음).

## 채팅 연결 티켓 (7단계 D2) — coupon-api com.couponrush.webchat + web-chat-service auth/ + libs/web-chat-contract
```
브라우저 ① POST /api/web-chat/tickets (로그인, coupon-api) → 200 {ticket, expiresAt}, Cache-Control: no-store
           coupon-api: 무작위 32바이트(SecureRandom, base64url 43자) → SET NX web-chat:ticket:{SHA-256(티켓)} = WebChatTicket JSON, EX 30s
        ② ws /ws/web-chat + STOMP CONNECT (ticket 헤더) → web-chat-service: GETDEL → 있으면 WebChatUser(userId, nickname)로 연결
```
| Redis 키 | 쓰는 쪽 | 내용 |
|---|---|---|
| `web-chat:ticket:{sha256}` | coupon-api 생성 / web-chat-service 꺼내며 삭제 | `{userId, nickname, issuedAt}`, TTL 30초 |
- **왜 티켓인가**: 브라우저 WebSocket은 Authorization 헤더를 못 붙이고, URL에 토큰을 싣지 않는 규칙. 로그인 확인은 JWT를 아는 coupon-api가 하고,
  web-chat-service는 JWT 비밀키도 users 테이블도 모른다(비밀값·데이터를 나누지 않음). 보낸 사람·닉네임은 티켓에 담겨 사칭 불가, 닉네임은 발급 시점 값.
- **1회용 = GETDEL**(꺼내면서 지우기, 원자적): GET 후 DEL로 나누면 같은 티켓 동시 연결이 둘 다 통과할 수 있다 — 동시 8연결 중 1개만 성공을 테스트로 고정.
- **키는 원문이 아니라 SHA-256 해시**(refresh token과 같은 방식): Redis 내용이 새도 쓸 수 있는 티켓이 없다. 짧은 TTL(30초)도 같은 이유.
- 형식(base64url 43자)이 아니면 Redis를 보기 전에 거절(긴 헤더로 해시 계산을 시키지 못하게). 키 규칙·값 모양은 계약 모듈 하나(WebChatTickets·WebChatTicket) —
  키 규칙은 밖에서 계산한 해시 값으로 고정(WebChatTicketsTest), 값은 필드 추가만(ignoreUnknown).
- 잘못된 티켓을 비로그인으로 낮춰 받지 않는다 — 연결을 거절해(WEB_CHAT_UNAUTHORIZED) 화면이 새 티켓으로 다시 연결하게(D4). 재연결도 매번 새 티켓.
  티켓 내용을 못 읽으면(계약 불일치) ERROR 로그 + 같은 거절. Redis 장애 = 확인할 수 없으니 WEB_CHAT_ERROR로 연결 종료.
- coupon-api: 회원이 없으면 404 USER_NOT_FOUND, Redis 저장 실패는 503 WEB_CHAT_TICKET_UNAVAILABLE. /api/web-chat/** 는 기본 규칙(로그인 필요)이라 SecurityConfig에 따로 없다.
  구조 규칙(ArchitectureTest): webchat → coupon·llm·search·chatbot 금지, web-chat-contract는 webchat 패키지만.
- 한계: 티켓 발급 횟수 제한 없음(로그인 회원만, 30초 뒤 사라짐 — 남용이 보이면 회원별 분당 한도). 티켓이 이벤트(방)에 묶이지 않음(연결 하나로 여러 방 구독 가능).

## 서버 간 전달 (7단계 D3) — web-chat-service room/(RedisWebChatMessagePublisher·WebChatRelayListener·WebChatRelay), config/WebChatRelayConfig
```
SEND (서버 A) → WebChatService: 도배·본문 → RedisWebChatMessagePublisher: PUBLISH web-chat:messages (JSON WebChatMessage) → 성공하면 저장 대기열(A만)
Redis ─▶ 모든 서버(A 포함)의 WebChatRelayListener (단일 스레드) → 자기 단순 브로커 /topic/events/{eventId}
```
- **보낸 서버도 자기 브로커에 직접 넣지 않는다**: Redis가 한 채널을 모든 구독자에게 같은 순서로 주므로 어느 서버에서 보든 대화 순서가 같다.
  직접 넣고 남에게만 보내면 서버마다 "자기 메시지가 먼저"가 되어 화면마다 순서가 다르다. 대가: 왕복 1번, Redis가 죽으면 같은 서버 안의 대화도 멈춤
  (연결 티켓도 Redis라 이미 같은 의존).
- **채널 하나에 모든 방**(본문의 eventId로 방을 고름). 방마다 채널 + 구독자 있는 방만 SUBSCRIBE는 서버가 안 보는 방을 받지 않지만 방별 인원 계산이 필요 —
  서버 몇 대 규모에선 불필요, 받는 양이 문제가 되면 그때. 채널 이름은 이 서비스만 써서 계약 모듈에 두지 않음.
- **리스너 단일 스레드**: RedisMessageListenerContainer 기본 실행기(SimpleAsyncTaskExecutor)는 메시지마다 새 스레드 → 순서가 뒤바뀔 수 있다(spring-data-redis 3.5.13 바이트코드로 확인).
  실행기는 Bean으로 등록하지 않는다(Executor Bean이 생기면 Boot 기본 applicationTaskExecutor가 물러남). 리스너에는 브로커 넘기기만 — 저장 같은 느린 일 금지.
- **저장은 보낸 서버만 한 번** — 받는 서버까지 저장하면 서버 수만큼 INSERT(행은 message_id UNIQUE가 막아도 쓰기는 N배). 발행 실패면 저장하지 않음(아무도 못 본 메시지가 기록에만 남지 않게).
- 실패: 발행(Redis) 실패 → WEB_CHAT_UNAVAILABLE을 /user/queue/errors로(연결 유지, 다시 보내면 됨). 읽을 수 없는 전달 메시지(형식·필수 값 없음·다른 버전) → WARN 후 버림.
  JSON은 Boot ObjectMapper(모르는 필드 무시) → 배포 중 필드 추가는 호환, 필드 삭제·이름 변경은 받는 쪽이 버린다.
- 한계: pub/sub은 저장하지 않는다(at-most-once) — 구독 연결이 끊긴 동안 그 서버 접속자는 메시지를 못 받는다(컨테이너가 다시 구독, 지난 대화에는 있음 → D4 재연결 때 기록 다시 조회).
  서버 간 순서는 Redis 기준이고 sentAt(각 서버 시계)과 몇 ms 어긋날 수 있다.
- **도배 제한도 Redis** (서버 메모리로 세면 서버마다 장부가 따로라 ① 동시에 켜진 대수만큼 한도가 늘고 ② 다른 서버로 다시 연결하면 0부터 — active-active라서 생기는 문제):
  `web-chat:rate:{userId}` ZSET(score = 보낸 시각 ms, member = 시도마다 UUID — 같은 ms 두 번도 따로), resources/redis/web-chat-rate-limit.lua 하나로
  ZREMRANGEBYSCORE(창 밖 정리) → ZCARD ≥ 한도면 0(세지 않음) → ZADD + PEXPIRE(창) → 1. 창 (now - 10s, now], 키는 창 길이 뒤 사라져 정리 작업 없음.
  시각은 앱 Clock(ARGV) — 테스트에서 고정 가능, 서버 간 NTP 차이(ms)는 10초 창에 무시할 만함. Redis TIME을 쓰면 시계 하나지만 테스트로 시간을 못 움직인다.
  Redis 장애면 거절(WEB_CHAT_UNAVAILABLE) — 통과시켜도 이어지는 발행이 같은 Redis라 어차피 실패. 고정 창 INCR은 경계에서 두 배까지 허용돼서 기존 미끄러지는 창을 유지했다.
  현업 메모: 메시지 한도는 앞단(게이트웨이)이 못 센다(WebSocket 안 STOMP 프레임을 해석하지 않음 — 앞단은 IP별 연결 수·연결 속도). 큰 서비스는 연결별 메모리 제한(느슨하게, Redis 앞 방어선) + 회원별 Redis 제한 두 겹 — 여기는 회원별 Redis만.
- 테스트 WebChatScaleOutTest: A = @WebChatIntegrationTest 컨텍스트, B = SpringApplicationBuilder로 띄운 두 번째 앱(같은 컨테이너, RedisConnectionDetails·JdbcConnectionDetails에서 주소).
  **B 설정은 명령줄 인자로** — 기본 속성(properties())은 우선순위가 낮아 infra/.env 값에 덮인다. probe는 그 서버 브로커로만 가므로 서버별 구독 확인에 쓴다.
  B로 보낸 테스트는 저장 완료까지 기다리고 끝낸다(다음 테스트의 "B 저장 수 0" 검사가 흔들리지 않게).
- 로컬 두 대: `.\gradlew :web-chat-service:bootRun --args="--server.port=8084"`, 확인 `docker exec coupon-rush-redis redis-cli PUBSUB NUMSUB web-chat:messages` → 2.

## 대화 저장 (7단계 D6) — web-chat-service room/(WebChatHistoryWriter·WebChatMessageRepository·WebChatHistoryService·WebChatHistoryController), 데이터베이스 web_chat
```
SEND → WebChatService: 도배·본문 검사 → 방에 발행 → WebChatHistoryWriter.enqueue (메모리 대기열, 기다리지 않음)
                                  전용 스레드(web-chat-history-writer) 0.2초마다 → 최대 500개 묶음 INSERT ... ON CONFLICT (message_id) DO NOTHING
GET /api/web-chat/rooms/{eventId}/messages?beforeId=&size= → WHERE event_id = ? [AND id < ?] ORDER BY id DESC LIMIT size+1 → 오래된 것부터 + nextBeforeId
```
- **원칙: 서비스마다 자기 데이터(database per service)**. 나누는 수준은 "같은 서버, 데이터베이스를 따로"
  (DB 서버를 따로 두지 않음 — 비용·로컬 환경 단순. 서버 분리는 트래픽·장애 격리가 필요할 때).
  핵심은 물리 분리가 아니라 **다른 서비스 데이터를 직접 읽지 않고 API·이벤트로만** 받는 것.
- 구성: 같은 Postgres 컨테이너에 데이터베이스 `web_chat`(이름 고정) + 전용 계정(WEB_CHAT_DB_USER, 기본 web_chat, 슈퍼유저 아님, web_chat의 주인).
  web-chat-service DataSource = jdbc:postgresql://POSTGRES_HOST:POSTGRES_PORT/web_chat, 자기 Flyway(web-chat-service/src/main/resources/db/migration, V1부터).
  **coupon_rush 의 PUBLIC CONNECT를 거뒀다** → web_chat 계정은 접속부터 거절("User does not have CONNECT privilege"). coupon-api 계정(슈퍼유저)은 영향 없음.
  9단계 coupon_batch 계정의 coupon_rush CONNECT는 coupon-api Flyway V12가 따로 준다.
- 초기화: infra/postgres/20-web-chat-db.sh (docker-entrypoint-initdb.d, 빈 볼륨 첫 생성 때만 자동). psql 변수 + `\gexec`로 "없으면 만들기" → 여러 번 실행해도 됨,
  단 이미 있는 계정의 비밀번호는 바꾸지 않는다. **기존 볼륨**: `docker compose up -d`(env·마운트 반영해 컨테이너 재생성, 볼륨 유지) 후
  `docker exec coupon-rush-postgres sh /docker-entrypoint-initdb.d/20-web-chat-db.sh`. .sh 는 .gitattributes 로 LF 고정(CRLF면 컨테이너 sh 가 실패).
  WEB_CHAT_DB_PASSWORD 는 compose 에서 필수(`:?`) — 없으면 `docker compose up` 자체가 멈춘다(빠뜨리면 바로 알게).
- 테이블 web_chat_messages(id IDENTITY, message_id UUID UNIQUE, event_id, sender_id, sender_nickname VARCHAR(50), content VARCHAR(500), sent_at TIMESTAMPTZ), 인덱스 (event_id, id).
  회원·이벤트 FK 없음 — users·coupons는 coupon-api 데이터베이스라 참조 불가 → **보낼 때의 닉네임을 복사**. VARCHAR(500)은 PostgreSQL이 글자(코드 포인트)로 세서 CONTENT_MAX와 같다.
  JPA 없이 JdbcTemplate (묶음 INSERT·커서 조회 두 가지뿐).
- **저장 때문에 대화가 느려지거나 멈추지 않게**: 방에 먼저 발행, 저장은 대기열에 넣기만. DB 실패 → 그 묶음을 들고 retry-delay(1s, 2배씩) 뒤 재시도, 그동안 뒤 묶음이 앞지르지 않음,
  max-attempts(5)를 넘기면 버리고 ERROR(저장할 수 없는 묶음 하나가 영원히 막지 않게). 대기열(10,000)이 차면 저장만 포기(WARN, 1·1000건마다).
  INSERT 는 트랜잭션 없이 → 중간 실패 후 재시도해도 ON CONFLICT로 중복 없음. 지표: savedCount / failedAttemptCount / droppedCount (10-3c부터 Micrometer → web_chat_history_*).
  전용 스레드: @Scheduled 스레드(= 브로커 하트비트 스케줄러)를 쓰면 DB가 느릴 때 하트비트까지 밀린다. SmartLifecycle phase MAX-1000 = WebSocket·브로커보다 늦게 멈추며 남은 것 1회 저장.
  Hikari connection-timeout 3000(ms 숫자 — "3s"는 바인딩 실패로 기동 실패했음), pool 4.
- 한계: 메모리 대기열이라 서버가 갑자기 죽으면 저장 전 메시지(≤ 0.2초 + 재시도 중 묶음)를 잃는다 — 채팅은 잃어도 되는 데이터로 보고 단순함을 택함
  (잃으면 안 되면 Kafka 같은 내구성 큐 경유). 저장 순서 id ≈ 보낸 순서(서버 1대 기준, D3 여러 대면 서버 간 몇 백 ms 엇갈릴 수 있음).
- 시각: WebChatService가 sentAt을 **마이크로초로 자른다**(PostgreSQL 정밀도) — 실시간으로 받은 값과 지난 대화의 값이 같게.
- 조회: 공개(방 구독과 같음), size 기본 50·최대 100, beforeId/size/이벤트 ID 오류는 400 WEB_CHAT_INVALID_REQUEST, DB 장애는 503 WEB_CHAT_HISTORY_UNAVAILABLE(대화는 계속).
  OFFSET이 아니라 id 커서 — 새 메시지가 와도 페이지가 밀리지 않고 뒤 페이지도 인덱스로 바로. 저장이 비동기라 방금 메시지는 아직 없을 수 있음 → 화면은 구독 먼저, 기록 조회 후 messageId로 합침(D4).
  경로 /api/web-chat/rooms/** 는 web-chat-service, /api/web-chat/tickets 는 coupon-api — 프록시가 경로로 나눈다(D4 Vite, 배포 땐 게이트웨이).
- 아직 없음: 보관 기간·정리(채팅은 개인정보 — 예: 이벤트 종료 후 30일, Spring Batch 연습 후보), 메시지 삭제·신고, 조회 횟수 제한.
- 테스트: @WebChatIntegrationTest(메타 애너테이션 — 설정을 같게 해 컨텍스트·컨테이너 공유, 저장 간격 50ms·재시도 200ms·page-size 3),
  Testcontainers Postgres(pgvector 이미지, 데이터베이스 web_chat) + Redis. DB 장애는 `ALTER TABLE web_chat_messages RENAME TO web_chat_messages_broken`( 복구).
  비동기 저장은 Awaitility로 조회 API를 기다림, 테스트마다 새 이벤트 ID(늦게 저장된 앞 테스트 메시지와 안 섞이게).
