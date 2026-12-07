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
  필터로 좁히고 벡터 유사도로 정렬하는 하이브리드로 추가.
