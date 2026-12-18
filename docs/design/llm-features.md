# LLM 기능 — 자연어 검색 · 챗봇 · MCP 서버

공통 기반(계약·요청·비용)은 [llm.md](llm.md).

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## 자연어 검색 (7단계 A2, llm-service) — client/FakeEventSearch, client/anthropic/EventSearch*, prompts/event-search.v1.txt
- 처리기는 type별로 캐시 키·LLM 호출·결과(completed / searchCompleted)만 고른다. 마감·멱등·예산·캐시·실패 처리 흐름은 문구 생성과 같다.
- **기준 날짜 = 접수 시각(requestedAt)의 한국 날짜**(처리 시각 아님, KstDates). 모델에게도 날짜·요일만 주고 시각은 주지 않는다.
  범위는 날짜 경계(0시)로만 — 같은 날 같은 질문이면 같은 조건 → 캐시 가능. "지금 진행 중"은 시각 범위가 아니라 OPEN 상태로.
- 캐시 키 = sha256(cacheIdentity(EVENT_SEARCH) + 정규화 질문 + 기준 날짜). 날짜가 바뀌면 "이번 주"의 뜻이 달라져 다른 키.
  LlmClient.cacheIdentity(type): 문구는 기존 값 그대로(fake:v1, …event-copy.v1…)라 기존 캐시 유지, 검색은 fake:search.v2(규칙 변경 때 올림) / …event-search.v1….
  ResponseCache.Entry(candidates, searchFilter, model) — 예전 캐시 값은 searchFilter=null로 읽힘. 쓸 수 없는 캐시 값은 실패가 아니라 캐시 없음으로 처리.
- Anthropic: 출력 형식 EventSearchOutput은 계약과 일부러 다르다 — 기간은 **한국 날짜 문자열 YYYY-MM-DD, 양끝 포함**(모델에게 "이번 주 = 월~일"이
  자연스럽고 시간대 계산을 맡기지 않음), "조건 없음"은 null 대신 빈 문자열·빈 목록(스키마 필드가 모두 필수). EventSearchOutputValidator가
  [from 0시, to+1일 0시) KST로 바꾸고, 단어 공백·빈 값·중복은 고쳐 받고, 단어 수/길이 초과·날짜 형식 오류·뒤집힌 범위는 거절(→ 1회 재생성 → INVALID_OUTPUT).
  재시도·서킷·거절·재생성 루프는 AnthropicLlmClient.generate 하나를 두 기능이 공유 (프롬프트·출력 형식·검증기만 다름).
- fake 규칙: "진행 중" → OPEN, "오픈 예정"·"시작 전" → UPCOMING, "종료된"·"끝난" → ENDED("끝나는"은 기간), "남은"·"재고" → availableOnly,
  오늘/내일/이번 주/다음 주/이번 달 → "시작·오픈·열리는"이 있으면 시작 범위, 아니면 종료 범위. 나머지 단어 → keywords(조사·일반어 제거, 5개·50자).
  "지금"·"현재"·"요즘"·"당장"은 키워드에서 뺀다(AI 조건은 키워드 ALL이라 남으면 진행 중 이벤트가 걸러짐 — 2026-11-16 수정).
  한 주는 월요일 시작. 실제 모델 품질이 아니라 흐름 확인용.
- 테스트: FakeEventSearchTest, EventSearchOutputValidatorTest, AnthropicLlmClientTest(검색 요청 모양·성공·재생성 후 INVALID_OUTPUT·캐시 식별자),
  ResponseCacheKeyTest(날짜별 키), LlmRequestFlowTest(검색 → COMPLETED + 조건), CostControlFlowTest(검색 캐시, 문구 캐시와 안 섞임).

## 자연어 검색 (7단계 A3, coupon-api) — com.couponrush.search, coupon/search/
```
POST /api/coupons/search {query 1~200자} (공개, 로그인하면 회원별 / 아니면 IP별 한도)
  ① 예산 소진(LlmBudgetGuard) / 검색 한도 초과(분 10·일 100) / 발행 실패 / 그 밖의 예외 → 그 자리에서 키워드 검색 → 200 FALLBACK(사유)
  ② llm_requests PENDING(type EVENT_SEARCH, requested_by = 회원 ID 또는 0, 마감 15초) → llm-requests → 202 PENDING + Location
GET /api/coupons/search/{id} → PENDING / COMPLETED(AI 조건 filter + DB 결과) / FALLBACK(TIMEOUT·LLM_UNAVAILABLE·BUDGET_EXCEEDED + 키워드 결과)
```
- **검색은 AI 없이도 동작한다** — LLM 쪽 문제는 에러가 아니라 FALLBACK + 사유(SearchFallbackReason)로 응답. 400은 입력 검증뿐.
- AI는 조건만, 조회는 항상 coupon-api DB: CouponService.search(CouponSearchCondition) — 목록과 같은 정렬(오픈 최신순)·50개·응답 형식.
  CouponSearchCondition은 coupon 패키지 표현(계약에 의존 안 함), 변환은 EventSearchService.toCondition (상태 이름 = CouponStatus).
- CouponSpecifications(Criteria): 단어는 이름·설명 부분 일치(lower, LIKE 이스케이프 — "50%"가 와일드카드가 되지 않게), AI 조건은 ALL·키워드 검색은 ANY,
  상태는 조회 시각 기준(CouponStatus.of와 같은 [start, end)), 기간 [from, to). availableOnly는 SQL(DB 카운터 < 총 수량)로 1차,
  Redis 재고로 2차 (DB 카운터는 늦게 따라오므로 "DB로 소진"만 확실 — 남은 수량 표시와 같은 기준).
- 키워드 검색(KeywordQuery): 공백 분리 → 문장부호·끝 조사 하나 제거(2자 이상 남을 때) → 1글자·일반어(쿠폰, 이벤트, 보여줘…) 제외 → 5개·50자. 뜻 해석 없음.
- 결과 저장: llm_requests.result = 검색 조건 JSON (LlmResultHandler가 searchFilter가 있으면 그것을, 아니면 후보를 저장).
  관리자 조회 API(/api/admin/llm/requests/{id})는 EVENT_COPY일 때만 후보를 읽는다(검색 행을 후보로 파싱하지 않게).
- 검색 조회는 소유자를 검사하지 않는다: 결과는 공개 이벤트 목록이고 UUID를 아는 것이 권한. 공개 경로라 만료 토큰이 와도 401 → refresh가 안 일어나서
  소유자 검사를 하면 본인 요청도 못 볼 수 있다. 문구 생성 요청 ID로 검색 조회하면 404 EVENT_SEARCH_NOT_FOUND.
- 비로그인 IP = getRemoteAddr. 리버스 프록시 뒤에 배포하면 server.forward-headers-strategy로 신뢰 프록시의 X-Forwarded-For를 쓰게 할 것
  (로컬은 Vite 프록시라 비로그인 전원이 127.0.0.1 한 한도를 나눠 씀). 한도 키: llm:search-rate:{user:ID|ip:주소}:d|m:… (문구 생성과 별도).
- 설정 app.llm.search.{request-timeout 15s, per-minute 10, per-day 100} (환경변수 없음). 마감이 짧아 실제 LLM이 늦으면 결과는 버려지고 비용은 나간다 (WARN 로그).
- 테스트: EventSearchApiTest(접수·PENDING·회원별 한도·400 / COMPLETED·빈 조건·관리자 조회 / LLM 실패·TIMEOUT·예산·한도 fallback / 404),
  CouponSearchTest(정렬·부분 일치·ALL/ANY·이스케이프·상태·기간 경계·Redis 재고·AND), KeywordQueryTest.
- 테스트 메모: 고정 날짜로 Redis 적재하는 테스트는 키 만료(종료 + 7일, 절대 시각)가 지나면 깨진다 — RedisCouponStockTest가 2026-11-13에 깨져 현재 시각 기준으로 바꿈.

## 챗봇 대화 (7단계 C1, coupon-api) — com.couponrush.chatbot, V8 chat_sessions / chat_turns → V9에서 chatbot_sessions / chatbot_turns로 이름 변경
```
POST /api/chatbot/sessions → 201 대화방     GET /api/chatbot/sessions → 내 대화방 20개(최근 순, title = 첫 질문 30자)
GET  /api/chatbot/sessions/{id} → 대화방 + 최근 턴 50개(오래된 것부터)
POST /api/chatbot/sessions/{id}/turns {message 1~500} (한 트랜잭션)
  ① 대화방 행 잠금(FOR UPDATE) + 소유자 확인(남의 방 404) → ② 최근 턴이 PENDING이면 409 CHATBOT_TURN_IN_PROGRESS
  ③ 예산(LlmBudgetGuard) → 챗봇 한도(llm:chatbot-rate:{userId}, 분 5·일 50) → ④ llm_requests PENDING(CHATBOT, 마감 60초) + chatbot_turns 저장 → 커밋
  ⑤ 커밋 후 llm-requests 발행(실패면 요청 FAILED(PUBLISH_FAILED) + 503 CHATBOT_UNAVAILABLE, 턴은 실패로 남음) → 202 PENDING 턴 + Location
GET  /api/chatbot/sessions/{id}/turns/{turnId} → PENDING / COMPLETED(answer) / FAILED(failureReason, retryable). 마감 지난 PENDING은 그 자리에서 TIMEOUT
```
- **턴 = 질문 + LLM 요청 하나**(chatbot_turns.llm_request_id UNIQUE FK). 답·상태·실패 사유·토큰은 llm_requests에만 — 답을 따로 저장하면
  결과 도착·타임아웃·늦은 결과·중복 결과마다 두 테이블이 어긋날 수 있어서. 결과 반영은 기존 LlmResultHandler 그대로(result = {"text"}).
- 왜 접수를 한 트랜잭션으로: 요청 행과 턴이 함께 생기거나 함께 없어야 하고, 발행은 커밋 뒤(결과가 행보다 먼저 오면 버려짐).
  그래서 LlmRequestService를 prepareChatbot(예산·한도·PENDING 저장, 호출자 트랜잭션 참여) / publish(커밋 후)로 나눴다.
- 방마다 기다리는 질문 1개: 답이 섞이거나 직전 답이 history에서 빠진 채 처리되지 않게. 동시 요청은 대화방 행 잠금으로 직렬화(동시 2개 → 202 + 409 테스트).
  답이 안 오면 마감(60초) 뒤 TIMEOUT이 되어 다시 질문할 수 있다. 다른 방은 막지 않는다.
- history = 답을 받은(COMPLETED) 최근 턴 최대 10개, 오래된 것부터 (최근 20턴을 살펴봄). 실패·대기 턴은 빼고 화면에는 보여 준다.
- 에러 코드는 챗봇용으로 바꿔 준다(CHATBOT_RATE_LIMITED / CHATBOT_DAILY_LIMIT_EXCEEDED / CHATBOT_BUDGET_EXCEEDED / CHATBOT_UNAVAILABLE) — 공통 LLM 코드 메시지가 "문구 생성" 기준이라.
  다시 보내기 = 새 턴(같은 턴을 재처리하지 않음). 프론트 메시지(api/errors.ts)는 C4에서.
- chatbot_sessions.user_id는 FK + ON DELETE CASCADE(대화는 회원 것), chatbot_turns → chatbot_sessions CASCADE, chatbot_turns → llm_requests는 RESTRICT.
  **테스트 정리 순서: chatbot_sessions → llm_requests → users** (턴이 남아 있으면 llm_requests를 못 지운다).
- 설정 app.llm.chatbot.{request-timeout 60s, per-minute 5, per-day 50} (환경변수 없음). 구조 규칙(ArchitectureTest): chatbot → llm은 허용, chatbot → search 금지, coupon·llm → chatbot 금지.
- 남은 것: 대화방 삭제·이름 바꾸기 없음, 오래된 대화 정리 없음, 대화방 수 상한 없음(한도로만 묶임).

## 챗봇 (7단계 C2, llm-service) — chatbot/, client/anthropic/AnthropicChatbotModel, prompts/chatbot.v1.txt
```
llm-chatbot-requests ─▶ LlmRequestConsumer.consumeChatbot (그룹 llm-service-chatbot, app.llm.chatbot.concurrency 2) ─▶ LlmRequestProcessor (멱등·마감·예산 동일, 캐시 없음)
  └▶ ChatbotOrchestrator.answer(회원, 질문+지난 10턴, 접수 시각, 마감)
       ① McpToolGateway.open(회원) — mcp-server initialize + tools/list (헤더 X-Mcp-Service-Token, X-Mcp-User-Id)
       ② ChatbotModel.start(질문, 도구 목록, 오늘 날짜) → next(toolsAllowed) ─┬ Answer → ChatbotReply (2000자로 자름, 빈 답 = INVALID_OUTPUT)
                                                                       └ ToolRequests → 도구 실행 → addToolResults → ②로
```
- **토픽을 나눈 이유(벌크헤드)**: 챗봇 질문 하나가 스레드를 수십 초 잡고, 그 안의 search_events가 다시 llm-requests(EVENT_SEARCH)를 만든다.
  같은 토픽·스레드면 챗봇이 기다리는 검색을 처리할 스레드가 없어(파티션이 그 스레드 담당이면 확정) 검색이 15초 마감 → 키워드 fallback이 된다.
  coupon-api가 type으로 토픽을 고른다(LlmTopics.requestTopicOf). 에러 핸들러는 하나(Bean)를 두 리스너가 공유, DLT는 원래 토픽별.
- **상한(질문 하나)**: 도구 최대 5회(넘는 호출은 실행하지 않고 "한도" 오류 결과 — 요청한 호출마다 결과가 하나씩 있어야 API가 받는다),
  토큰 20,000(모든 호출 합, 넘으면 다음 호출은 도구 없이), 마감 5초 전부터 새 호출 안 함(LLM_UNAVAILABLE). 한도에 닿으면 끊지 않고 도구를 끈 마지막 답 1회
  → 실제 최대 = 상한 + 호출 1회분. 도구를 껐는데도 도구를 요청하면 INVALID_OUTPUT. 실패해도 쓴 토큰은 모두 합쳐 보고(예산 기록).
- **회원은 연결 헤더로만** — open(userId)에서 정해지고 모델은 도구 인자로 바꿀 수 없다(get_my_coupons 인자 없음). 도구는 전부 조회 전용.
  MCP_SERVICE_TOKEN이 비면 open이 LLM_UNAVAILABLE(+ERROR 로그). 연결 실패도 LLM_UNAVAILABLE(모델 호출 0). 도구 호출 실패는 예외가 아니라 isError 결과 → 모델이 설명.
- 질문마다 MCP 연결을 새로 연다(헤더에 회원이 실려 회원별 연결이 필요, 수십 ms라 무시할 만함).
- **FakeChatbotModel**(기본): 발급 말("발급해", "받아줘" …) → 발급 말을 뺀 검색 + "발급은 직접" 안내 / 내 쿠폰 말 → get_my_coupons / "3번 이벤트" → get_event /
  인사 → 도구 없이 안내 / 그 외 → search_events(문장 그대로). 도구 1회 → 결과를 틀에 넣은 답. 지난 대화는 쓰지 않는다. 토큰은 글자 수로 흉내.
- **AnthropicChatbotModel**: tools = mcp-server tools/list의 JSON Schema 그대로(properties·required·additionalProperties), 응답은 `Message.toParam()`으로
  **그대로** 이어 붙임(thinking 블록 보존 — append-only), 도구 결과는 한 user 메시지에 모두, 도구를 끌 땐 tool_choice none(정의는 유지),
  thinking 미전송(적응형), effort = app.llm.anthropic.effort(low), max_tokens 8000, fallbacks "default". refusal → CONTENT_REFUSED, max_tokens → INVALID_OUTPUT.
  재시도·서킷 브레이커는 AnthropicLlmClient와 공유(createMessage → guarded). 시스템 프롬프트 끝에 오늘 날짜·요일. **실제 API로는 아직 미확인**.
- 설정 app.llm.chatbot.{concurrency, max-tool-calls, turn-token-cap, max-tokens, deadline-margin, mcp.{url(MCP_SERVER_URL), service-token(MCP_SERVICE_TOKEN), request-timeout 25s}}.
- 제한: 컨테이너(llm 프로필)로 띄운 llm-service는 mcp-server(호스트 127.0.0.1)에 닿지 않는다 → 챗봇은 호스트 bootRun에서만. mcp-server 컨테이너화는 나중.

## MCP 서버 (7단계 B1·B2) — backend/mcp-server, com.couponrush.mcpserver, 포트 8082
```
MCP 클라이언트 ─ POST/GET /mcp (Streamable HTTP, 세션 헤더 Mcp-Session-Id) ─▶ HttpServletStreamableServerTransportProvider
  └▶ McpSyncServer (serverInfo coupon-rush, instructions: 조회 전용·발급은 url 안내)
       ├ search_events {query 1~200자} → POST /api/coupons/search → PENDING이면 0.5초마다 GET .../{id} (최대 20초) → COMPLETED/FALLBACK
       ├ get_event {eventId ≥ 1}       → GET /api/coupons/{id}
       └ get_my_coupons {} (B2, 로그인) → 사람: GET /api/users/me/coupons (Bearer 그대로) / 서버: GET /internal/users/{id}/coupons
```
- **SDK: io.modelcontextprotocol.sdk:mcp-core + mcp-json-jackson2 2.1.0** (Spring AI 없음). 2.2.0은 reactor-core 3.9.0-RC1 의존이라 Boot 3.5(reactor 3.7)와 안 맞음.
  전송이 HttpServlet이라 ServletRegistrationBean(asyncSupported)으로 등록. API는 jar를 javap로 확인함 — Tool.builder()(인자 없음)·securityValidator는
  deprecated → Tool.builder(name, jsonMapper, schemaJson), httpHeaderValidator 사용. MCP 프로토콜 매퍼는 Spring ObjectMapper와 분리(new ObjectMapper()).
- 다른 모듈에 의존하지 않는다 (coupon-api와는 공개 REST만, 응답 DTO는 필요한 필드만 + ignoreUnknown).
- 계층 (2026-11-21 분리): tool/EventTools(MCP 입구 = 컨트롤러: 도구 스키마·설명, 인자 검사, 결과·오류를 CallToolResult로) →
  event/EventQueryService(서비스: coupon-api 조회 + 결과 가공, MCP를 모름) → couponapi/CouponApiClient(바깥 REST 호출). 결과 모양은 event/EventViews.
- 도구 결과: 본문은 JSON 문자열. 이벤트마다 statusLabel(한국어), 기간은 "yyyy-MM-dd HH:mm KST", **url = 프론트 이벤트 페이지(발급은 사람이 여기서)**.
  search_events는 searchMethod AI_FILTER(조건 conditions) / KEYWORD(keywords + fallbackReason)를 알려 준다. 도구 주석 readOnly·idempotent·openWorld=false.
- 실패는 예외가 아니라 isError=true + 한국어 설명 (모델이 읽고 인자를 고치거나 사용자에게 설명). 404 → "찾을 수 없습니다: {coupon-api 메시지}",
  400 → 입력 오류, 5xx·연결 실패·검색 대기 초과 → 잠시 후 다시. coupon-api 타임아웃 연결 2초·응답 5초. 인자 검사는 핸들러도 직접 한다(빈 질문·0 이하 ID → coupon-api 호출 없음).
- 보안: server.address=127.0.0.1(루프백만 — 공개 도구는 인증 없이 쓰므로), Host 허용 목록 app.mcp.allowed-hosts(DNS 리바인딩 방지, 위반 421).
  컨테이너로 띄울 때(C2)는 compose 내부 네트워크만, 호스트 포트는 열지 않는다.
- **인증 (B2)** — auth/Caller(Anonymous / User(accessToken) / Service(userId)), auth/CallerAuthentication:
  **누구인지는 HTTP 헤더로만, 도구 인자로는 절대 안 받는다** (get_my_coupons 스키마는 properties {} + additionalProperties false — 프롬프트 인젝션으로 남의 쿠폰 조회 방지).
  | 헤더 | Caller | get_my_coupons |
  |---|---|---|
  | Authorization: Bearer {access} | User | GET /api/users/me/coupons에 같은 Bearer (mcp-server는 검증 안 함, 만료·블랙리스트는 coupon-api) |
  | X-Mcp-Service-Token(=MCP_SERVICE_TOKEN) + X-Mcp-User-Id | Service | GET /internal/users/{id}/coupons + X-Internal-Token(=INTERNAL_API_TOKEN) |
  | 없음 / 서비스 토큰만 | Anonymous / Service(null) | 호출 없이 "로그인이 필요합니다" 도구 오류 |
  거절(HTTP, initialize부터): 틀린 서비스 토큰·사용자 ID만 → 401, 서비스 토큰 + Bearer 함께·잘못된 사용자 ID·중복 헤더 → 400.
  SDK 연결: httpHeaderValidator(Host → 인증 순서) + contextExtractor(**HTTP 요청마다** Caller → exchange.transportContext()) — 세션 단위가 아니라 토큰을 바꾸면 다음 호출부터 반영.
  coupon-api 401: 사람 경로는 UNAUTHENTICATED("로그인이 필요합니다: {사유}" + 토큰 넣는 법), 내부 경로는 설정 오류라 UNAVAILABLE + ERROR 로그(두 서비스 INTERNAL_API_TOKEN 불일치).
  검색도 사람의 Bearer를 함께 보내 한도를 회원별로 (공개 경로라 만료 토큰이면 비로그인 처리). 서비스 호출(챗봇)의 검색은 coupon-api 내부 API
  POST /internal/users/{id}/coupons/search + X-Internal-Token으로 보내 **그 회원의 한도**로 센다(C2 — 공개 경로면 모든 챗봇 검색이 127.0.0.1 하나의 비로그인 한도를 나눠 씀).
  결과 폴링은 공개 GET /api/coupons/search/{id} 그대로.
  토큰 두 개를 나눈 이유: 구간마다 필요한 것만 가진다(llm-service는 coupon-api 내부 토큰을 모름, coupon-api는 MCP 토큰을 모름).
  mcp-server도 infra/.env를 읽는다(spring.config.import, 작업 폴더 backend/mcp-server).
- 테스트 McpToolsTest: 공식 SDK 클라이언트(HttpClientStreamableHttpTransport)로 실제 연결, coupon-api는 WireMock. 포트 고정 18082
  (Host 허용 목록을 기동 전에 정해야 해서 임의 포트 불가). 도구 목록·주석, PENDING 기다림(시나리오), FALLBACK, 대기 초과, 빈 인자, 404 메시지, 500, 연결 끊김 후 세션 유지.
  Host 위조(421)는 Java HttpClient가 Host 헤더를 못 바꿔 자동 테스트 없음 — curl로 수동 확인.

## LLM 다음 기능 계획 (7단계 이후 기능, 2026-11-09 수립 — 미구현)
```
[Claude Code 등 외부 MCP 클라이언트] ─┐
[llm-service ChatbotOrchestrator] ───────┴→ [mcp-server] ─REST→ [coupon-api] → DB
[프론트] ─HTTP→ [coupon-api] ─Kafka 요청/응답→ [llm-service]
```
- 자연어 검색: LLM은 질문 → 검색 필터 추출만, 실제 조회는 DB. 없는 이벤트를 지어낼 수 없고 결과 검증이 쉽다.
  검색은 AI 없이도 동작해야 하므로 LLM 실패 시 키워드 검색 fallback.
- MCP 서버는 별도 서비스(mcp-server). 처음엔 coupon-api 안 /mcp를 생각했으나 MSA 관점에서 변경 —
  선착순 발급을 처리하는 핵심 서비스에 AI용 프로토콜·트래픽·보안 노출면을 넣지 않는다(llm-service 격리와 같은 원칙).
  MCP는 도메인 로직 없는 프로토콜 어댑터(API Gateway/BFF 역할). 서비스가 늘어나도 창구 하나로 묶는다.
  llm-service에 두지 않는 이유: 도구를 "쓰는" 쪽이고 공개 포트가 없어 외부 클라이언트가 붙을 수 없다.
- 도구는 전부 조회 전용. 챗봇이 "발급해줘"를 받으면 이벤트 페이지 링크로 안내만 (발급 경로 LLM 금지 규칙).
- 오케스트레이터 = llm-service 안 단일 에이전트 tool use 루프. 멀티 에이전트(라우터 + 전문 에이전트)는 도구 3개 규모에선
  복잡도·비용만 늘어 제외, 도구가 늘면 재검토.
- fake 제공자로도 오케스트레이터 전체 흐름(Kafka·MCP·DB 조회·제한)은 실제로 동작한다. fake는 LLM 판단만 규칙으로 대신
  (키워드 → 도구 호출, 도구 결과 → 템플릿 답변). 도구 선택 품질·답변 자연스러움은 실제 키로 마지막에 확인.
- 벡터 검색(pgvector 임베딩)은 보류: Anthropic에 임베딩 API가 없어 별도 제공자(Voyage 등)나 로컬 모델이 필요하고,
  이벤트 수가 적은 지금은 필터 추출로 충분. 의미 검색("커피 할인" → "아메리카노 쿠폰")이 필요해지면
  필터로 좁히고 벡터 유사도로 정렬하는 하이브리드로 추가. → 2026-12-11 착수: 아래 "의미 검색 — 임베딩 (7단계 E)"

## 의미 검색 — 임베딩 (7단계 E, 2026-12-11~) — embedding-service/(Python), coupon-api search/(E2~)
보류했던 벡터 검색을 로컬 임베딩 모델로 추가한다. "커피" → "아메리카노 쿠폰"처럼 글자가 달라도 뜻이 가까우면 찾는다.
```
관리자 쿠폰 생성 ─▶ coupon-api ─(커밋 후 비동기, HTTP)─▶ embedding-service ─▶ 벡터 → coupon_embeddings 저장   (E2)
검색 결과 만들 때 ─▶ coupon-api ─(HTTP, 질문 1번)─▶ embedding-service ─▶ 질문 벡터                          (E3)
                     └ SQL 하나: 조건(상태·기간·남은 수량) AND (키워드 일치 OR 뜻 거리 < 기준값), 가까운 순 50개
```
**결정 (2026-12-11)**
- Python으로 새 기능: 기존 mcp-server를 옮기는 대신(잘 돌아가는 코드를 옮길 이유가 약함) 모델을 직접 돌리는 부분만 Python — "역할에 맞는 언어".
  Anthropic에는 임베딩 API가 없어 로컬 모델 → API 키·요금 없음. 운영이라면 유료 임베딩 API(OpenAI·Cohere·Voyage 등)도 후보.
- 실행 = **ONNX Runtime 직접** + tokenizers. sentence-transformers는 ONNX로 돌려도 PyTorch가 필수 의존이라 뺐다(이미지·메모리).
  대신 sentence-transformers가 하던 ① 조각내기 ② 모델 통과 ③ 빈칸 뺀 평균(1_Pooling = mean) ④ 길이 1 정규화를 embedder.py가 직접 한다.
- 패키지 도구 **uv** (lock 파일 = Gradle Wrapper 역할). 폴더는 저장소 루트(backend/는 Gradle 루트라 섞지 않음, frontend/와 같은 자리).
- 벡터는 coupon-api Postgres의 **별도 표** coupon_embeddings(쿠폰당 한 줄). 쿠폰 글은 거의 안 바뀌므로 만들 때 1번 계산 →
  검색 때는 질문만 모델에 넣고 비교는 DB 쿼리 하나(pgvector). 모델을 바꾸면 이 표만 다시 채운다(model 열 = 이름@버전).
- 검색 = 키워드 OR 뜻 유사도 + 가까운 순 정렬 (정렬만 바꾸면 키워드가 안 맞는 쿠폰은 여전히 안 나옴).
- 인증 = 새 토큰 EMBEDDING_API_TOKEN (X-Internal-Token 헤더). 방향마다 다른 토큰 — 새도 그 구간만.

**모델 선택 — 비교 측정 (2026-12-11, 같은 PC, 쿠폰 12개 × 검색어 12개, "정답 쿠폰들이 빠짐없이 맨 위에 오는가")**

| | multilingual-e5-small (처음 고름) | multilingual-e5-base | **ko-sroberta-multitask (선택)** |
|---|---|---|---|
| 맞힌 검색어 | 5/12 | 6/12 | **12/12** |
| 정답 − 오답 점수 차(평균) | −0.006 | −0.005 | **+0.153** |
| 점수 범위 | 0.75~0.87 (몰림) | 0.74~0.86 | −0.03~0.70 (잘 벌어짐) |
| 프로세스 메모리 | 843MB | 1,523MB | **579MB** |
| 글 1개 / 32개 | 7.7ms / 236ms | 27ms / 1,244ms | 21ms / 574ms |
| 모델 파일 · 차원 | 465MB · 384 | 1.1GB · 768 | 421MB · 768 |

- e5는 "커피"에 아메리카노가 꼴찌(운동화보다 아래), "야식"에 제주 항공권 1위. 평균·정규화 코드 문제가 아님을 확인
  (출력 last_hidden_state, 토큰 `<s> ▁que ry : ▁커피 </s>`, 빈칸 테스트 통과) — 작은 다국어 모델이 짧은 한국어 단어 뜻을 구분하지 못함.
- ko-sroberta: 한국어 문장 유사도(KorNLI·KorSTS) 학습, 접두어 없음, 최대 128조각(쿠폰 설명 500자 중 뒤는 잘릴 수 있음 — 이름이 앞이라 검색 영향 작음).
  **라이선스 표시 없음**(e5는 MIT) — 학습·포트폴리오 용도. 상업 서비스라면 확인 필요. 큰 후보(BGE-M3 등 2GB+)는 이 PC 메모리로 제외.
- 12문항은 작은 시험 — E4에서 더 큰 평가 세트로 다시 확인하고 기준값을 정한다.

**embedding-service (E1)** — 저장소 루트 embedding-service/, 서비스 8085 / 관리 9085 (8084는 채팅 두 번째 서버)
- 구조: config.py(환경변수, ../infra/.env 읽기) · embedder.py(ModelSpec + OnnxEmbedder) · service.py(준비 상태·접두어·지표) · api.py(HTTP 입구) · metrics.py · main.py.
  입구는 HTTP만, 업무는 service — 다른 모듈과 같은 규칙.
- `POST /internal/embeddings` {texts 1~32개·각 1~1000자·공백만 X, kind query|passage} → {model "jhgan/ko-sroberta-multitask@8fca7c9", dim 768, vectors}.
  에러 {"code","message"}: 400 INVALID_INPUT, 401 UNAUTHORIZED(본문을 읽기 전 미들웨어에서), 503 MODEL_NOT_READY, 500 INTERNAL_ERROR. 모르는 필드는 무시.
- kind는 부르는 쪽이 고르고 접두어는 모델(ModelSpec.prefixes)이 정한다 — ko-sroberta는 없음, e5로 바꾸면 "query: "/"passage: ". coupon-api는 kind만 보낸다.
- 모델·버전(커밋)은 코드(KO_SROBERTA)에 고정, 환경변수로 두지 않음(모델마다 토크나이저·빈칸 토큰·최대 길이·접두어가 달라 이름만 바꾸면 안 됨).
- 기동하면 뒤에서 모델을 읽고 연습 계산 1번 → READY. 그 전엔 /readyz 503·요청 503, 읽기 실패면 /livez 503(Pod 재시작). 모델 읽기 약 1.5초(캐시 있을 때).
- 서비스 포트는 메인 스레드 uvicorn, 관리 포트(/actuator/health·/actuator/prometheus — Spring 앱과 같은 경로라 수집 설정 재사용)는 daemon 스레드 uvicorn
  (uvicorn은 메인 스레드에서만 종료 신호를 받음). 서비스 포트에 지표·문서(/docs) 없음.
- 지표: embedding_requests_total{outcome=success|invalid|unauthorized|not_ready|error}, embedding_texts_total{kind}, embedding_duration_seconds{kind} — 기동 때 모든 값으로 미리 생성.
  프로세스 메모리·CPU 지표는 Linux(컨테이너)에서만 값이 나온다.
- EMBEDDING_API_TOKEN이 비면 기동 실패. 모델 파일은 Hugging Face 캐시(로컬 `%USERPROFILE%\.cache\huggingface`), 컨테이너는 이미지에 미리 넣는다 —
  이미지·compose(E5 ①②)는 [infra.md](infra.md)의 "임베딩 서비스 이미지 (E5)", 진행·다음(k8s) 계획은 [../progress.md](../progress.md)의 E5.
- 테스트(pytest 41개): test_api.py 30(가짜 모델 — 정상·접두어·인증 401·토큰을 본문보다 먼저·입력 400 9종·깨진 JSON·준비 전 503·연습 계산·읽기 실패 livez 503·500 형식·동시 16·관리 포트·지표 0부터·결과별 집계·서비스 포트에 지표 없음),
  test_embedder.py 11(실제 모델, `-m model` — 768·정규화·이름@버전·접두어 없음·같은 글 같은 값·빈칸 무관·128조각 자르기·검색어 5개 정답이 맨 위).
- Windows 메모: HF 캐시가 심볼릭 링크를 못 써 경고(HF_HUB_DISABLE_SYMLINKS_WARNING=1로 끔) — 동작은 같고 복사본으로 저장.

**쿠폰 벡터 저장 (E2, coupon-api)** — V13 coupon_embeddings, com.couponrush.search.embedding, coupon/CouponCreatedEvent
```
CouponService.create ─ (트랜잭션 안) CouponCreatedEvent 발행
   └ CouponEmbeddingListener @TransactionalEventListener(AFTER_COMMIT) → 가상 스레드 → CouponEmbeddingService.embedCoupon
CouponEmbeddingBackfillScheduler (1분, ShedLock "coupon-embedding-backfill") → backfill():
   GET /internal/info(지금 모델·dim) → 벡터 없음 OR model ≠ 지금 모델인 쿠폰 32개씩(최대 10묶음) → POST /internal/embeddings → upsert
```
- coupon은 이벤트만 발행 — ArchUnit "쿠폰 패키지는 검색에 의존하지 않는다" 그대로. 발급 경로(coupon/issue) 변화 없음.
- V13: coupon_id PK FK **ON DELETE CASCADE**(파생 데이터, 테스트 정리 순서 그대로), model VARCHAR(100)(이름@버전), embedding **vector(768)**, updated_at.
  `CREATE EXTENSION IF NOT EXISTS vector` 를 마이그레이션에도 (테스트 DB·새 DB). 인덱스 없음(수십 개 — 전체 비교가 빠름).
- 비동기 = 가상 스레드 직접(Thread.ofVirtual) — Executor Bean 을 등록하지 않으려고. 서버가 도중에 꺼지면 사라지지만 채우기가 다시.
  관리자 응답은 기다리지 않는다(동기면 임베딩 서비스가 느릴 때 최대 3초 — "AI 쪽 문제가 핵심 기능에 번지지 않게").
- 실패는 예외로 내보내지 않음: EmbeddingUnavailableException·DataAccessException → WARN + 지표. 그 사이 지워진 쿠폰(FK)은 건너뜀.
- dim ≠ 768 이면 저장하지 않고 ERROR (표 크기 고정 → 크기가 다른 모델은 새 마이그레이션이 필요하다는 신호).
- 쿠폰 글 = 이름 + "\n" + 설명(없으면 이름만) — 이름이 앞이라 128조각에서 잘려도 남는다. 쿠폰 수정 API가 없어 다시 계산 규칙은 수정 기능이 생길 때.
- 저장은 JdbcTemplate(CouponEmbeddingRepository) — vector 를 JPA 로 쓰려면 Hibernate 추가 모듈, E3 검색도 `<=>` SQL. 벡터는 "[0.1,…]"::vector.
  ddl-auto validate 는 엔티티 있는 표만 검사 → 영향 없음.
- EmbeddingClient: RestClient + JdkClientHttpRequestFactory, 연결 1s·응답 3s, **HTTP/1.1 고정**(JDK 기본 HTTP/2 는 평문 http 에서 h2c 업그레이드를 시도해
  본문 있는 POST 가 끊김 — 테스트에서 WireMock RST_STREAM 으로 발견, uvicorn 도 h2c 미지원). 응답 개수·크기 검사, 모든 실패 → EmbeddingUnavailableException.
- 설정 app.embedding.{base-url = EMBEDDING_SERVICE_URL(기본 http://localhost:8085), token = EMBEDDING_API_TOKEN(비면 기능 전체 꺼짐), connect/read-timeout,
  backfill.{enabled, initial-delay 30s, interval 1m, batch-size 32, max-batches-per-run 10, lock-at-least-for 50s, lock-at-most-for 5m}}.
- 지표: coupon_embedding_attempts_total{trigger=create|backfill, result=success|failure}(호출 한 번 — create = 쿠폰 하나, backfill = 묶음 하나),
  coupon_embedding_saved_total{trigger}(저장한 쿠폰 수). 기동 때 미리 생성.
- embedding-service 에 `GET /internal/info` → {model, dim} 추가 (토큰 필요, 준비 전 503).
- 테스트: EmbeddingClientTest 8(WireMock 단독 — 요청 모양·토큰·401/503·시간 초과·꺼짐·개수/크기 불일치·글 규칙·pgvector 형식),
  CouponEmbeddingIntegrationTest 7(실제 Postgres + FakeEmbeddingServer — 생성 후 저장·실패해도 생성 성공 후 채우기·묶음 채우기·모델 교체 덮어쓰기·dim 불일치 거부·info 실패·토큰 없음),
  CouponEmbeddingSchemaTest 4(768 저장·CASCADE·크기 거부·쿠폰당 한 줄). @IntegrationTest 에 FakeEmbeddingServer(WireMock 동적 포트, DynamicPropertyRegistrar 로 base-url,
  요청 글 수만큼 결정적 벡터를 만드는 transformer) — 컨텍스트 하나를 공유한다. 전체 테스트 통과(coupon-api 356).
- 실제 확인 (2026-12-11, compose + bootRun + uv run): 기동 38초 뒤 기존 로컬 쿠폰 7개 채움("쿠폰 벡터 7개를 채웠습니다", 768차원·모델 이름@버전) →
  embedding-service 끈 채 쿠폰 추가 → 채우기 WARN 1줄, coupon-api readyz 200·조회 정상 → 다시 켜자 다음 주기(약 1분)에 채움. 지표 attempts backfill success 2·failure 1, saved 8.
  pgvector 미리 보기(E3 쿼리): "치킨" → "치킨 두두두두" 0.814 1위, "커피" → "커피 50% 할인" 0.387 1위(설명이 길면 점수가 낮아짐 — E4 기준값에서).

**검색 하이브리드 (E3, coupon-api)** — search/embedding/SemanticCouponMatcher, coupon/search(CouponSearchCondition.semanticIds)
```
EventSearchService 결과를 만들 때 (COMPLETED = AI 조건 / FALLBACK = 키워드 검색, 두 길 모두)
  └ SemanticCouponMatcher.match(검색 단어) ─ POST /internal/embeddings {kind:"query"} (응답 대기 1초) ─▶ 질문 벡터
       └ CouponEmbeddingRepository.findNearest: 같은 model 의 벡터 중 뜻 점수 ≥ 0.32(E4), 가까운 순 최대 200개 ID
  └ CouponService.search(조건 + semanticIds): WHERE 조건(상태·기간·남은 수량) AND (키워드 일치 OR id IN 뜻 ID)
                                              ORDER BY 뜻 순위(CASE id …, 키워드로만 맞은 것은 뒤) → 시작일 최신순 → id, LIMIT 50
```
- 결정 (2026-12-14): 모델에는 질문 전체가 아니라 **뽑힌 단어**(AI 조건의 keywords / KeywordQuery 결과)를 공백으로 이어 넣는다 —
  "이번 주 커피"의 날짜 말은 AI 조건이 거르고, 벡터에 섞이면 뜻이 흐려진다. 단어가 없으면 뜻 검색 없음(이미 제한 없음 = SKIPPED).
- 결정: 기준값 = 뜻 점수(1 − 코사인 거리), app.embedding.search.min-similarity. E3 는 0.35 임시값 → **E4 에서 0.32** (아래 "기준값 평가 (E4)").
- 두 단계(ID 먼저 → 쿠폰 조건 검색)로 나눈 이유: coupon 패키지는 search 를 모른다(ArchUnit) → search 가 벡터로 ID 만 계산해 넘기고,
  coupon 은 "이 ID 도 포함, 이 순서 먼저"만 안다. pgvector 연산자는 JPA Criteria 로 못 쓰니 벡터 쪽만 SQL.
  후보 200개는 상태·기간 조건 전이라, 쿠폰이 아주 많아지면(가까운 것이 전부 끝난 쿠폰) 맞는 쿠폰이 빠질 수 있다 — 그때는 한 SQL 로 합치기 검토.
- 정렬은 SQL 에서(Specification 이 orderBy, PageRequest 는 정렬 없음 — count 쿼리에서는 Spring Data 가 정렬을 지운다): LIMIT 에 가까운 쿠폰이 잘리지 않게.
- 응답에 필드 추가 `semantic`: USED(벡터 비교함, 가까운 게 없어도) / UNAVAILABLE(꺼짐·느림·이상한 응답·DB 오류) / SKIPPED(단어 없음·기능 꺼짐), PENDING 은 null.
  필드 추가만이라 화면·mcp-server(ignoreUnknown) 그대로. 화면 표시는 E3 에서 안 함.
- 실패는 예외가 아니라 UNAVAILABLE + WARN — 검색은 지금 키워드 결과 그대로("AI 없이도 동작" 원칙). 검색어 대기는 query-timeout 1초
  (쿠폰 글은 read-timeout 3초 그대로 — EmbeddingClient 가 RestClient 두 개).
- 같은 AI 결과를 여러 번 조회하면 그때마다 검색어 벡터를 다시 계산한다(글 1개 약 0.03초) — 캐시는 필요해지면.
- 지표: event_search_semantic_total{result=used|unavailable|skipped} — 결과를 만들 때마다(= embedding-service 검색어 호출 기준). 기동 때 미리 생성.
- 설정 app.embedding.{query-timeout 1s, search.{min-similarity 0.32, candidate-limit 200}} (환경변수 없음).
- 테스트: SemanticSearchIntegrationTest 6(축 방향 단위 벡터로 점수를 정확히 정함 — 키워드 없이 뜻으로 찾기·가까운 순·기준값 아래 제외·벡터 없는 쿠폰은 키워드로 뒤에,
  AI 조건 길에서 상태 조건 유지·질문 대신 단어를 보냄, 다른 모델 벡터 제외, 503 → 키워드 그대로, 2초 지연 → 1초 안에 키워드 결과, 단어 없으면 호출 안 함),
  CouponSearchTest +3(ID OR 키워드·순서, ID 에도 상태 조건, 키워드 없으면 ID 무시), EmbeddingClientTest +2(kind=query, 검색어만 짧게 기다림),
  EventSearchApiTest 는 가짜 embedding-service 를 비우고 시작(semantic=UNAVAILABLE, 결과 그대로). CouponEmbeddingIntegrationTest 는 끝나고 스텁을 비운다
  (가짜 벡터는 성분이 모두 양수라 서로 점수가 높다 — 남은 스텁이 다른 테스트 검색에 번지면 결과가 늘어난다).
- 실제 확인 (2026-12-14, compose + bootRun + uv run, 시험 쿠폰 6개를 SQL 로 넣고 1분 채우기로 벡터 → 끝나고 삭제, 예산 소진 값으로 바로 키워드 길):
  "커피" → 아메리카노 1+1(0.501)·커피 50% 할인(0.387) [키워드만이면 커피 50% 할인 하나], "야식" → 떡볶이 야식 세트(0.561)·치킨 두두두두(0.391),
  "운동화" → 러닝화 할인(0.468), "노트북" → 노트북 특가, "치킨" → 치킨(0.814)·떡볶이 야식(0.387). 응답 0.1초 안팎(첫 요청 1.1초).
  embedding-service 끄자 semantic=UNAVAILABLE·키워드 결과(0.02초)·WARN, 지표 used 5·unavailable 2.
  **E4 참고**: "커피" → 카페라떼 반값 0.335·스타벅스 기프티콘 0.319 로 기준값 0.35 바로 아래(빠짐), 관계없는 쿠폰은 0.24 이하 — 0.30 근처가 경계 후보.

**기준값 평가 (E4, 2026-12-15)** — embedding-service/eval/(coupon-search-eval.json, evaluate.py → report.md), tests/test_search_threshold.py
- 평가 세트: 쿠폰 40개(카페·음식·패션·운동·전자·여행·문화·생활) × 검색어 30개 — 종류: 같은 말·비슷한 말·넓은 말·정답 없음·헷갈리는 말.
  정답은 사람이 정한 것(Claude 초안) — "음료에 디저트를 넣나" 같은 판단이 들어 있다. 고치면 evaluate.py 를 다시 돌린다.
- 잰 방식: coupon-api 와 같은 규칙(쿠폰 글 = 이름 + 줄바꿈 + 설명, 검색어 단어를 공백으로, 뜻 점수 = 내적), 하이브리드 = 키워드(모든 단어 포함) OR 뜻 점수 ≥ 기준값.
  DB·coupon-api 없이 Python 에서 모델만으로 — 실제 검색과 같은 숫자. 합계 기준(검색어 평균이 아님 — 정답 많은 넓은 말이 더 무겁게).

| 기준값 | 찾은 비율(recall) | 맞은 비율(precision) | 정답 없는 검색어에 나온 수 |
|---|---|---|---|
| 키워드만 | 0.24 | 0.88 | 0 |
| 0.30 | 0.75 | 0.42 | 2 |
| **0.32 (채택)** | **0.73** | **0.49** | **1** |
| 0.35 (E3 임시) | 0.63 | 0.54 | 1 |
| 0.39 (F1 최대 0.65) | 0.58 | 0.74 | 1 |
| 0.40 | 0.56 | 0.75 | 0 |

- 결정 (2026-12-15): **0.32** — 놓치지 않기 쪽. 0.35 보다 정답을 10%p 더 찾고(카페라떼·숙소 등) 엉뚱한 결과 수는 같다.
  잘못 붙는 결과는 대부분 가까운 순 뒤쪽이라 앞자리는 그대로. 0.40 은 엉뚱한 결과 0 이지만 비행기·여행 정답이 많이 빠진다.
- 지킴이: tests/test_search_threshold.py(@model) 가 application.yml 의 min-similarity 를 읽어 평가 세트로 재고 찾은 비율 ≥ 0.70·맞은 비율 ≥ 0.45·
  엉뚱한 결과 ≤ 1, 키워드보다 찾은 비율 +0.3 이상을 검사 → 모델·쿠폰 글 규칙을 바꾸면 깨진다 = 다시 재고 정할 때.
- 기준값으로 못 고치는 것 (모델 한계, 메모):
  - 넓은 말에 약하다 — "운동" → 헬스장·요가 0.1~0.2, "외식"·"여행"도 비슷. 어떤 기준값으로도 못 잡는다(AI 조건 단어가 구체적이면 낫다).
  - 어디에나 끼는 쿠폰 — 짧고 뜻이 흐린 이름("게임기 사은품 증정", 로컬의 "오픈 기념 쿠폰")이 관계없는 검색어에 0.25~0.43.
  - 한 글자 검색어("책"·"빵"·"옷")는 키워드 검색 길(KeywordQuery)에서 단어가 버려져 단어 없음 → 뜻 검색도 SKIPPED, 제한 없는 목록 (E3 이전부터. 평가는 단어를 그대로 넣어 잼).
- 실제 확인 (2026-12-15, compose + bootRun + uv run, 시험 쿠폰 6개 → 끝나고 삭제, 예산 소진 값으로 키워드 길): "커피" → 아메리카노·커피 50% 할인·**카페라떼 반값(0.365, 0.35 에선 빠짐)**,
  "야식" → 떡볶이 야식·치킨, "운동화" → 러닝화, "숙소" → 호텔 숙박(키워드 불일치, 뜻으로), "병원 진료" → 오픈 기념 쿠폰(0.326, 위 "어디에나 끼는 쿠폰").
  응답 0.1초 안팎(첫 요청 2.4초 — 기동 직후), embedding-service 끄자 UNAVAILABLE·키워드 결과 0.02초, 지표 used 11.
