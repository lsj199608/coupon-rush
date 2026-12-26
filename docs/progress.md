# 진행 상황

단계 목록과 단계별 진행 기록. 작업을 시작하기 전에 현재 단계(맨 아래 [ ] 항목)를 확인하고, 작업이 끝나면 여기를 갱신해 함께 커밋한다(여러 PC에서 이어서 작업).
설계 내용은 단계 기록이 아니라 docs/design/ 의 해당 문서에 쓴다.

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## 개발 순서
1. 프로젝트 뼈대 + docker-compose (Postgres, Redis, Kafka)
2. 소셜 로그인 + JWT
3. 쿠폰 발급 API (DB 기반)
4. Redis로 재고 차감 개선 + 동시성 테스트
5. Kafka 비동기 처리
6. React 화면 연동
7. LLM 기능 (이벤트 문구 생성 → 자연어 검색 → 챗봇) + WebSocket 채팅방(D)
8. AWS + Kubernetes 배포 (2026-11-24 순서 변경: Spring Batch보다 먼저)
9. Spring Batch (종료된 이벤트 결과 집계)
10. 모니터링 — Prometheus + Grafana (2026-12-04 추가: 관리형으로 옮기기 전에 — 옮기기 전후를 지표로 비교하려고)
11. 관리형으로 옮기기 (모니터링 다음 — 마지막): ① 도메인 + ALB + ACM (2026-11-29 결정) ② Postgres만 AWS RDS로 (2026-11-24 결정)
## 진행 상황
작업 단계가 끝날 때마다 이 섹션을 갱신하고 함께 커밋한다. (여러 PC에서 이어서 작업하기 위함)

- [x] 1. 프로젝트 뼈대 + docker-compose
- [x] 2. 소셜 로그인 + JWT
  - 카카오/네이버/구글 로그인, Flyway 도입, Access(30m)+Refresh(14d, Redis), refresh/logout API,
    로그아웃 블랙리스트, JWT 인증 필터, /api/users/me
- [x] 3. 쿠폰 발급 API (DB 기반) — 상세: docs/concurrency-notes.md
  - 쿠폰 생성/조회/발급/내 쿠폰 API, V2(coupons, coupon_issues), V3(coupons.version)
  - 순진한 구현으로 초과 발급 재현: 재고 100 / 1000명 → 907건 발급 (lost update)
  - DB 락 3방식 구현 + 비교 (CouponIssuer 전략. 3단계 당시 기본은 조건부 UPDATE, 4단계부터 REDIS). 재고 100 / 1000명은 세 방식 모두 정확히 100건.
    최대 경합(재고 1000 / 1000명) 평균: 조건부 UPDATE 2,413ms / 비관적 락 5,143ms / 낙관적 락 12,815ms(충돌 5,221회)
  - 결론: 선착순(경합 극심)에는 조건부 UPDATE. 공통 한계는 DB 한 행 직렬화 + 커넥션 풀 점유 → 4단계 Redis
- [x] 4. Redis로 재고 차감 개선 + 동시성 테스트 — 설계·키·비교표·정합성은 [design/coupon-issue.md](design/coupon-issue.md)의 "Redis 발급 (4단계)" 섹션
  - IssueStrategy.REDIS 추가, **API 기본 방식을 REDIS로 변경** (COUPON_ISSUE_STRATEGY로 DB 방식 선택 가능)
  - Lua 원자 판정, SUCCESS만 DB 저장, 보상 Lua, 생성 시 afterCommit 적재, sync API
  - 1,000명 / 10,000명 / 중복 요청 모두 초과·중복 발급 0. 10,000명에서 Redis가 DB 락 방식보다 7~11배 빠름
  - 측정 중 Lua 스크립트 로딩 성능 버그 발견·수정, 보상 정합성 검증, 보상 불가능한 경우의 선택지 정리(미구현)
  - (선택) HTTP 부하 테스트(k6 등)로 처리량 비교 — 테스트 회원/토큰 생성 스크립트 필요
- [x] 5. Kafka 비동기 처리 — 설계·토픽·키·202 흐름·멱등/재시도/DLT·보상·한계·측정은 [design/coupon-issue.md](design/coupon-issue.md)의 "Kafka 비동기 발급 (5단계)" 섹션
  - [x] 기본 파이프라인: Lua SUCCESS → PENDING(Redis) → Kafka(acks=all, idempotence, key=eventId, 파티션 3) → 202 + requestId
        → 컨슈머가 CouponIssue + IssueRequest(COMPLETED/FAILED) 저장, GET /api/issue-requests/{id}. mode=async 기본, sync 유지
  - 결과: 정확성 OK(재고 100/1000명, 1000/1000명 모두 초과·중복 0). 첫 측정(워밍업 없음)은 접수 3.4s, DB 반영 30s
    → 워밍업 후 재측정은 아래 "성능 측정" 항목
  - [x] 컨슈머 신뢰성: 멱등(유니크 위반 = 중복이면 정상), 지수 백오프 재시도(0.5s→1s→2s), DLT(coupon-issue-requests.DLT)
        + DLT 컨슈머가 FAILED(RETRY_EXHAUSTED) + 보상, DB 저장 성공 후에만 오프셋 커밋 — 실제 DB 장애·실제 커밋 오프셋으로 검증
  - [x] Redis ↔ DB 정합성(docs 6장): 보상 Lua 멱등화(restored Set, requestId 기준 1회), 발행 실패로 취소된 요청은 컨슈머가
        발급하지 않음(PUBLISH_CANCELLED), 대조 점검(관리자 API + 10분 스케줄러, 불일치만 WARN), 남은 한계 문서화
  - [x] 성능 측정(docs 7장, AsyncIssueBenchmarkTest, 워밍업 1회 후 1회 측정): 재고 1000 / 1000명 기준
        응답 p99 동기 178ms → 비동기 27ms, 모든 응답 2.5s → 0.6s / DB 반영 완료 2.5s → 12.0s (컨슈머 건당 처리가 병목)
        파티션·컨커런시: 이벤트 1개는 늘려도 그대로(키 = 쿠폰 ID → 한 파티션), 이벤트 6개 동시는 3/1 26s → 3/3 14s → 6/6 7.3s.
        완료 시간은 가장 많이 몰린 파티션이 결정(해시 충돌 주의), 파티션당 약 50건/s
  - 추가 개선 후보 (5단계 범위 밖, 필요할 때): **배치 컨슈머**(묶음 INSERT + issued_quantity +N + 커밋 1회 — 이벤트 1개의
    DB 반영 속도를 올리는 유일한 방법), Lua 안 XADD/PENDING으로 유령 발급 구간 제거, 오래된 PENDING 대조 워커, PENDING 기록 1왕복화
- [x] 6. React 화면 연동 — [design/frontend.md](design/frontend.md)의 "프론트엔드 (6단계)" 섹션
  - [x] 프로젝트 세팅 + 로그인: Vite + React + TS, React Router, TanStack Query, axios. Vite 프록시(/api, /oauth2, /login/oauth2 → 8080)
        카카오/네이버/구글 로그인, AuthContext + ProtectedRoute, 헤더(닉네임·로그아웃), axios 인터셉터(Bearer 첨부, 401 → refresh → 재시도)
        백엔드: 로그인 성공 리다이렉트에서 access token 제거(URL에 토큰 없음) → 프론트가 refresh 쿠키로 access 획득
  - [x] 이벤트 목록(상태 뱃지) / 상세(기간·남은 수량·서버 시각 기준 카운트다운) / 발급(202 → 1초 폴링, 결과별 UI) / 내 쿠폰
        백엔드: GET /api/coupons 목록 추가, 응답에 status·serverTime, 남은 수량은 Redis 기준
  - [x] 관리자 이벤트 생성 폼(검증 + 생성 직후 Redis 재고 적재 확인), 모바일 반응형, 에러 바운더리, 404, 주요 흐름 테스트
  - [x] 실제 브라우저 수동 확인(로그인·발급·관리자·모바일 폭) 2026-11-07 — docs/manual-check.md 기록표
  - (선택, 미실시) Playwright E2E
- [ ] 7. LLM 기능  ← **지금: E5 ⑤ 문서·수동 확인 (아래 E 의미 검색)**. 문구 생성·자연어 검색·MCP·챗봇·채팅(D)·E1~E4 완료. 설계: LLM은 별도 서비스(llm-service)로 분리, coupon-api ↔ llm-service는 Kafka 요청/응답,
      DB는 coupon-api만(llm_requests), llm-service는 공개 포트 없음·LLM 키 단독 보유. Anthropic 공식 Java SDK, 기본·테스트는 fake 제공자
      (키 없으면 자동 fake). 레이트 리밋 사용자당 분 5회 / 일 50회, 마감 60초, 일일 토큰 예산 50,000(초과 시 거절, 사용량 Redis 기록).
      첫 기능: 관리자 이벤트 문구 생성 → 관리자가 확인·수정 후 저장 (V6 coupons.description, nullable)
  - [x] 0) Gradle 멀티모듈 전환: backend/src → backend/coupon-api/src (동작 변화 없음, 기존 테스트 전부 통과)
  - [x] 1) 메시지 계약 모듈 :llm-contract (폴더 libs/llm-contract, com.couponrush.llm.contract) — [design/llm.md](design/llm.md)의 "LLM 메시지 계약" 메모
  - [x] 2) coupon-api 쪽 (com.couponrush.llm): V5 llm_requests, POST /api/admin/llm/event-copy(202), GET /api/admin/llm/requests/{id},
        결과 컨슈머(전용 그룹·컨테이너), 타임아웃(조회 시 즉시 + 30초 스케줄러), 레이트 리밋 Lua — [design/llm.md](design/llm.md)의 "LLM 요청 (coupon-api)" 메모
  - [x] 3) llm-service 뼈대 + fake 제공자 (com.couponrush.llmservice) — [design/llm.md](design/llm.md)의 "llm-service" 메모.
        실제 실행 확인: bootRun 2개 + curl로 202 → PENDING → 약 1초 후 COMPLETED(후보 3개),
        llm-service를 끄면 60초 후 TIMEOUT(그동안 GET /api/coupons 정상), 다시 켜면 남은 요청을 "마감 지남"으로 건너뜀(LLM 호출 0)
  - [x] 4) 실제 LLM: AnthropicLlmClient(공식 SDK 3.2.0, 기본 모델 claude-sonnet-5-5, effort low), 키 없으면 자동 fake,
        SDK 재시도 + Resilience4j 서킷 브레이커, 구조화된 출력 + 개수·길이 검증(1회 재생성), 거절 처리 — [design/llm.md](design/llm.md)의 "Anthropic 제공자" 메모.
        테스트는 WireMock만 (실제 API 호출 없음 — 실제 키로 확인은 아직 안 함)
  - [x] 5) 비용 통제: 응답 캐시(24h) + 일일 토큰 예산 50,000(LLM_DAILY_TOKEN_BUDGET) + 사용량 Redis 기록 — [design/llm.md](design/llm.md)의 "비용 통제" 메모
  - [x] 6) V6 coupons.description (VARCHAR(500) NULL, 공백만이면 CHECK로 거부): 생성 요청·응답(목록·상세)에 description.
        앱은 앞뒤 공백 제거, 공백만이면 null, 501자 이상 400. 길이 상한 = LLM 후보 설명 상한(테스트로 고정). 요청에 없으면 null(하위 호환)
  - [x] 7) 프론트: 관리자 폼에 설명 칸 + AI 문구 추천 패널(키워드·톤 → 2초 폴링 → 후보 3개 → 고르면 이름·설명 채움, 저장은 [이벤트 만들기]),
        사유별 안내·재시도, 상세 화면에 설명 — [design/frontend.md](design/frontend.md)의 "프론트엔드 (6단계)"의 "AI 문구 추천" 메모. 브라우저 수동 확인은 아직
  - [x] 8) compose `llm` 프로필 + llm-service Dockerfile(멀티스테이지, JRE·비root·헬스체크), Kafka INTERNAL 리스너(kafka:29092) 추가,
        **Kafka 데이터가 볼륨에 안 남던 1단계부터의 버그 수정**(KAFKA_LOG_DIRS), 수동 확인 절차 docs/manual-check.md.
        실제 확인: 이미지 빌드 → 4개 컨테이너 healthy → llm-requests 직접 발행 → 컨테이너가 kafka:29092 로 받아 COMPLETED 응답,
        kafka 컨테이너를 다시 만들어도 토픽 유지
  - [x] 수동 확인 2026-11-07 (docs/manual-check.md A~G 모두 통과, fake 제공자): 로그인·발급·관리자 생성·AI 문구(캐시·한도)·
        장애 격리(llm-service 중단 → TIMEOUT, 재기동 시 마감 지난 요청 건너뜀)·예산 초과·모바일 폭
  - [ ] **실제 Claude API 호출은 아직 한 번도 확인 안 함** (H 미실행, 비용). 처음 anthropic으로 켤 때 manual-check H 절차로 1회 확인할 것 —
        SDK의 Bearer 키 전달, fallbacks 형식, 구조화된 출력 스키마가 실제 API에서 통하는지
  - [ ] 다음 기능: 자연어 검색 → MCP 도구 계층 → 챗봇(오케스트레이터) — 계획 2026-11-09 수립, 아직 시작 안 함.
        설계는 [design/llm-features.md](design/llm-features.md)의 "LLM 다음 기능 계획" 메모. 2026-11-10 결정: 순서 A → B → C, 벡터 검색 없이, API 키 없음(fake로 진행)
    - [ ] 0) 사전: manual-check H로 실제 Claude 호출 1회 확인 — API 키가 없어 **C2(tool use) 전까지 미룸**
    - [x] A1) 계약: LlmRequestType.EVENT_SEARCH, EventSearchInput(query ≤ 200), 결과 searchFilter = EventSearchFilter
          (keywords ≤ 5개·각 50자, statuses, start/end 범위 [from, to), availableOnly), EventSearchStatus(= CouponStatus 이름, CouponTest 검사),
          V7 ck_llm_requests_type에 EVENT_SEARCH — [design/llm.md](design/llm.md)의 "LLM 메시지 계약" 메모. 수동 확인 2026-11-11(Kafka 직접 발행 → FAILED 응답, 문구 생성 회귀 OK)
    - [x] A2) llm-service: LlmClient.extractSearchFilter(input, 오늘 KST 날짜), fake 규칙(FakeEventSearch),
          Anthropic event-search.v1 프롬프트 + EventSearchOutput(날짜 문자열 양끝 포함) + 검증기, 캐시 키에 기준 날짜 — [design/llm-features.md](design/llm-features.md)의 "자연어 검색 (llm-service)" 메모.
          수동 확인 2026-11-13(Kafka 직접 발행: 이번 주·내일·상태·남은 수량·빈 조건, 같은 질문 cached, Redis 사용량, AI 문구 추천 회귀 OK)
    - [x] A3) coupon-api: POST /api/coupons/search(공개, 202 PENDING 또는 200 FALLBACK) + GET /api/coupons/search/{id} 폴링,
          조건 → Criteria 조회(CouponSpecifications), 한도·예산·발행 실패·LLM 실패·마감 15초 → 키워드 검색 fallback — [design/llm-features.md](design/llm-features.md)의 "자연어 검색 (coupon-api)" 메모.
          수동 확인 2026-11-13(bootRun 2개 + curl: AI 조건 COMPLETED(상태·예정·남은 수량·빈 조건), llm-service 중단 → 15초 후 FALLBACK/TIMEOUT,
          분당 한도 초과 → 즉시 FALLBACK/RATE_LIMITED, 목록·AI 문구 추천 회귀 OK).
          한도 확인은 결과를 기다리지 않고 POST만 연속으로 (fake 꺼진 상태에서 폴링까지 하면 1회 15초라 분 한도에 안 걸림)
    - [x] A4) 프론트: 이벤트 목록 검색창(?q=) → AI 조건 칩 / 키워드 검색 안내 + 결과 카드 — [design/frontend.md](design/frontend.md)의 "프론트엔드"의 "자연어 검색" 메모.
          브라우저 수동 확인 2026-11-13 통과 (AI 조건 칩·URL ?q=·뒤로 가기 재사용·llm-service 중단 시 키워드 검색 안내·전체 보기·모바일 폭)
    - [x] B1) mcp-server 모듈 (8082, 공식 MCP Java SDK 2.1.0 코어, 서블릿 Streamable HTTP /mcp) — 조회 전용 도구
          search_events(PENDING이면 최대 20초 기다려 한 번에) / get_event. get_my_coupons는 B2(인증)와 함께 — [design/llm-features.md](design/llm-features.md)의 "MCP 서버 (mcp-server)" 메모.
          실행 확인: bootRun → initialize 200 + 세션, 위조 Host 421, 루프백 외 주소 접속 불가.
          Claude Code 연결 확인 2026-11-14(claude mcp add --transport http): 검색 AI_FILTER·상세·발급 요청은 링크 안내·coupon-api 중단 시 도구 오류 설명 OK.
          B3에서 인증(B2)·get_my_coupons까지 다시 확인
    - [x] B2) 인증 + get_my_coupons(인자 없음) — 2026-11-17 결정: 사람은 access token 직접 입력(OAuth는 외부 공개 때), 서비스 토큰도 B2에서.
          사람 = Authorization: Bearer → coupon-api /api/users/me/coupons에 그대로 전달 / 서버(C2 챗봇) = X-Mcp-Service-Token + X-Mcp-User-Id
          → coupon-api 내부 API GET /internal/users/{id}/coupons(X-Internal-Token, ROLE_INTERNAL_SERVICE). 새 env MCP_SERVICE_TOKEN·INTERNAL_API_TOKEN
          — [design/llm-features.md](design/llm-features.md)의 "MCP 서버" 메모의 "인증 (B2)". 테스트: McpToolsTest(get_my_coupons·연결 인증), InternalApiTest
    - [x] B3) 수동 확인 2026-11-21 (docs/manual-check.md K1~K9): Claude Code에 Bearer 헤더로 연결 → get_my_coupons(웹 내 쿠폰과 일치)·
          search_events(AI_FILTER, 회원별 검색 한도)·get_event·발급은 링크 안내·남의 쿠폰 요청 무시, 로그아웃 토큰·헤더 없음 → "로그인이 필요합니다",
          헤더 거절 curl(틀린 서비스 토큰·ID만 401, 잘못된 ID·Bearer 동시 400, 정상 200, 내부 API에 사용자 JWT 403)
    - [x] C1) 대화 저장 + 질문 API — [design/llm-features.md](design/llm-features.md)의 "챗봇 대화 (7단계 C1, coupon-api)" 메모. V8 chatbot_sessions / chatbot_turns(턴 = 질문 + LLM 요청, 답은 llm_requests에만),
          POST /api/chatbot/sessions/{id}/turns(202 + 폴링), 방마다 대기 중 질문 1개(409), 한도 분 5·일 50(별도 카운터), 최근 답 받은 10턴을 history로.
          계약: LlmRequestType.CHATBOT(회원만), ChatbotInput / ChatbotTurn / ChatbotReply. (C1 당시 llm-service는 임시 고정 답변 → C2에서 실제 챗봇으로 교체)
          챗봇은 캐시하지 않음. 테스트: ChatbotApiTest(17), 계약·llm-service 챗봇 테스트. 실제 실행 확인은 아직
    - [x] C2) llm-service 챗봇 — [design/llm-features.md](design/llm-features.md)의 "챗봇 (7단계 C2, llm-service)" 메모. ChatbotOrchestrator(tool use 루프: 도구 5회·질문당 토큰 20,000·마감 5초 전 중단,
          넘으면 도구를 끄고 마지막 답 1회), McpToolGateway(공식 MCP SDK 클라이언트, 질문마다 연결, X-Mcp-Service-Token + X-Mcp-User-Id),
          FakeChatbotModel(말 규칙 → 도구 1개 → 틀 답, 발급 요청은 검색 + 링크 안내) / AnthropicChatbotModel(Claude tool use, 응답 그대로 이어 붙임).
          **챗봇 전용 토픽 llm-chatbot-requests + 전용 스레드**(검색 도구가 만드는 EVENT_SEARCH를 막지 않게), 서버 호출 검색은
          coupon-api 내부 API /internal/users/{id}/coupons/search(회원별 한도). 새 env MCP_SERVER_URL. 테스트: ChatbotOrchestratorTest·FakeChatbotModelTest·
          McpToolGatewayTest(내장 Tomcat + SDK 서버)·AnthropicChatbotModelTest(WireMock)·CostControlFlowTest. 실제 실행 확인은 아직
    - [x] C3) 실제 연결 확인 2026-11-19 (docs/manual-check.md I1~I7, fake): bootRun 3개 + API로 내 쿠폰·검색(AI 경로)·상세·발급 거절·
          다른 회원 사칭 무시·회원별 검색 한도·mcp-server 중단 시 즉시 LLM_UNAVAILABLE(다른 API 정상). 답 0.8~2.3초.
          주의: PowerShell 5.1 스크립트는 BOM 있는 UTF-8로 저장해야 한글 리터럴이 안 깨진다 (확인 중 이벤트 이름이 깨져 검색 0건이 나왔음 — 앱 문제 아님)
    - [x] C4) 프론트 챗봇 창 — [design/frontend.md](design/frontend.md)의 "프론트엔드"의 "챗봇 창" 메모. 헤더 [AI 챗봇](로그인 시) → 오른쪽 아래 창(모바일 전체 화면),
          대화방 조회를 마지막 턴이 PENDING일 때만 1초 폴링, 답 속 주소는 링크(같은 사이트면 화면 이동), 실패 사유·[다시 보내기], [새 대화].
          테스트 ChatbotPanel.test.tsx(9). 브라우저 수동 확인 2026-11-20 완료 (docs/manual-check.md J).
          확인 중 메모: fake 검색은 "커피쿠폰"(붙여 쓰기)·"진행"(한 단어)을 못 알아들어 0건 — fake 규칙 한계로 두기로 함(고치지 않음, 실제 모델은 이해)
  - [ ] D. WebSocket 이벤트 채팅방 (사람 ↔ 사람) — 목적: WebSocket 경험(연결·STOMP·연결 인증·scale-out). 계획 2026-11-18,
        B2·B3를 끝낸 뒤 시작. 설계는 [design/web-chat.md](design/web-chat.md)의 "WebSocket 채팅 계획" 메모. 챗봇(C)과는 별개 기능 (챗봇 답변 푸시는 SSE가 더 맞음)
    - [x] D1) web-chat-service 모듈(8083): Spring WebSocket + STOMP(SockJS 없음, 단순 브로커), 이벤트별 방 /topic/events/{id}, 보내기 /app/events/{id}/chat,
          메시지 500자(코드 포인트)·회원별 도배 제한(10초 5개, 미끄러지는 창, 탭 합산), 거절 사유 /user/queue/errors(연결 유지) /
          주소 위반·비로그인 보내기는 ERROR 프레임 + 연결 종료, Origin 허용 목록, 프레임 8KB·느린 클라이언트 제한, 하트비트 10초.
          D1 당시 인증은 인터페이스만(전원 비로그인) → D2에서 티켓 인증 — [design/web-chat.md](design/web-chat.md)의 "채팅 서버 (D1)" 메모.
          테스트: WebChatRoomTest(실제 STOMP 클라이언트)·WebChatServiceTest·WebChatRateLimiterTest·WebChatRulesTest. bootRun 기동·헬스·Origin 403 확인
          (2026-11-21 이름 정리로 chat-service → web-chat-service, 컨트롤러/서비스 분리 — CLAUDE.md "이름 규칙")
    - [x] D2) 연결 인증 — [design/web-chat.md](design/web-chat.md)의 "채팅 연결 티켓 (D2)" 메모. coupon-api POST /api/web-chat/tickets(로그인, 패키지 com.couponrush.webchat)
          → 무작위 32바이트(base64url 43자) → Redis web-chat:ticket:{SHA-256} = {userId, nickname, issuedAt}, 30초, no-store 응답
          → web-chat-service가 STOMP CONNECT ticket 헤더로 GETDEL(1회용, 원자적) → 그 회원으로 연결. 티켓 없음 = 비로그인(읽기만),
          없는·만료·재사용·형식 오류·깨진 내용 = ERROR WEB_CHAT_UNAUTHORIZED + 연결 종료. 계약 모듈 libs/web-chat-contract(키 규칙·값 모양).
          인증 인터페이스는 구현이 하나라 없앰(WebChatTicketAuthenticator 클래스). 새 env 없음(REDIS_HOST/PORT 재사용).
          테스트: WebChatTicketsTest(키 고정 해시·형식·JSON), WebChatTicketApiTest(7), WebChatRoomTest(18: 실제 티켓으로 연결, 재사용·없는 티켓·형식·
          동시 8연결 중 1개만·깨진 내용), ArchitectureTest(webchat 규칙 2개). 두 서비스를 함께 띄운 실제 확인은 D4(화면)에서
    - [x] D6) 대화 저장 (2026-11-22, 순서 변경: D2 → **D6** → D3 → D4 — 화면(D4)에서 지난 대화까지 한 번에 만들려고) — [design/web-chat.md](design/web-chat.md)의 "대화 저장 (D6)" 메모.
          web-chat-service **자기 데이터베이스 `web_chat`**(같은 Postgres 서버, 전용 계정 web_chat, 자기 Flyway V1 web_chat_messages) — coupon_rush 에는 접속 권한도 없음
          ("서비스마다 자기 DB" 첫 사례). 계정·DB는 초기화 스크립트 infra/postgres/20-web-chat-db.sh(기존 볼륨은 직접 1회 실행). 새 env WEB_CHAT_DB_PASSWORD(필수)·WEB_CHAT_DB_USER.
          방에 먼저 보내고 메모리 대기열 → 전용 스레드가 0.2초마다 묶음 INSERT(ON CONFLICT message_id 무시), 실패는 1s→2s→4s→8s 재시도 후 버림 — DB가 죽어도 대화는 계속.
          지난 대화 GET /api/web-chat/rooms/{eventId}/messages?beforeId=&size= (공개, 최근 50 기본·최대 100, id 커서, nextBeforeId).
          테스트: WebChatHistoryWriterTest(5: 묶음·넘침·재시도 간격·순서·포기·종료 저장), WebChatHistoryTest(5: 저장 값·페이지·중복·400·DB 장애 중 보내기 계속 → 복구 후 저장),
          WebChatRoomTest 그대로 통과. 초기화 스크립트는 임시 컨테이너로 확인(계정 생성·coupon_rush 접속 거절·재실행), 임시 DB에 bootRun → 일반 계정으로 Flyway 적용·조회 200/400
    - [x] D3) scale-out (2026-11-23) — [design/web-chat.md](design/web-chat.md)의 "서버 간 전달 (D3)" 메모. Redis 채널 web-chat:messages 하나(모든 방), **보낸 서버도 Redis를 거쳐 받음**(모든 서버가 같은 순서),
          리스너는 단일 스레드(컨테이너 기본 실행기는 메시지마다 새 스레드 → 순서 뒤섞임), 저장은 받은 서버만 한 번, Redis 발행 실패 = WEB_CHAT_UNAVAILABLE(저장 안 함).
          LocalWebChatMessagePublisher → RedisWebChatMessagePublisher + WebChatRelayListener. 새 env 없음.
          테스트: WebChatScaleOutTest(4: 같은 컨테이너로 두 번째 앱 B를 띄워 A↔B 양방향·저장 1회(B 저장 수 0)·두 서버 같은 순서·깨진 전달 메시지 버림),
          RedisWebChatMessagePublisherTest(2), WebChatServiceTest(발행 실패 → 저장 안 함). 실제 bootRun 2대(8083·8084) 기동 → PUBSUB NUMSUB 2 확인.
          + 도배 제한을 서버 메모리 → **Redis**로(web-chat:rate:{userId} ZSET 미끄러지는 창, Lua 하나) — 서버가 여러 대여도·다른 서버로 다시 연결해도 회원 하나로 합산.
          테스트 WebChatRateLimiterTest(8, 실제 Redis: 서버 두 대 한 장부·동시 32스레드·키 TTL·Redis 끊김 → WEB_CHAT_UNAVAILABLE), WebChatScaleOutTest에 A·B 합산 거절 추가(5)
    - [x] D4) 프론트 채팅 패널 (2026-11-24, 브라우저 창 2개 수동 확인 docs/manual-check.md L1~L11 통과) — [design/frontend.md](design/frontend.md)의 "프론트엔드"의 "이벤트 채팅" 메모.
          이벤트 상세 아래 WebChatPanel(@stomp/stompjs 7.5.0, 지수 백오프 재연결 1s→30s, 연결마다 새 티켓), 구독 먼저 → 지난 대화(useInfiniteQuery, beforeId) → messageId로 합침,
          다시 연결되면 지난 대화 다시 읽기, 비로그인은 읽기만 + 로그인 안내. Vite 프록시 /api/web-chat/rooms·/ws/web-chat(ws) → 8083을 /api보다 먼저(routes.test.ts가 순서 검사).
          테스트: api/webChat.test.ts(8, stompjs 대역), components/WebChatPanel.test.tsx(12), EventPages(연결 1회). 실제 확인: 5173 프록시 경유 Node 스크립트(티켓은 Redis 직접)로
          회원 2 + 비로그인 1 송수신·도배 거절·비로그인 보내기 ERROR·지난 대화 페이지·티켓 API 8080 라우팅 OK
    - [-] D5) **건너뜀 (2026-11-24 결정)** — 남은 수량 실시간 푸시(상세 3초 폴링 대체). 실무에서 흔한 방식은 폴링 + 짧은 캐시라서,
          8단계 배포 때 리버스 프록시(Nginx) 1초 캐시(proxy_cache_lock)로 대신한다 — 1만 명이 보고 있어도 coupon-api 조회는 이벤트당 초당 약 1번.
          최근 50개 Redis 보관은 D6(DB 조회)로 대신함 — 조회가 몰려 DB가 부담되면 그때 캐시로
  - [ ] E. 의미 검색 — 임베딩 (2026-12-11 결정: 11단계보다 먼저, Python 새 모듈 embedding-service) — [design/llm-features.md](design/llm-features.md)의 "의미 검색 — 임베딩 (7단계 E)".
        결정: 모델 jhgan/ko-sroberta-multitask(비교 측정으로 e5-small에서 변경) + ONNX Runtime 직접(PyTorch 없음), uv, 저장소 루트 폴더,
        벡터는 coupon-api의 coupon_embeddings(pgvector, 쿠폰당 한 줄), 검색은 키워드 OR 뜻 유사도, 인증 EMBEDDING_API_TOKEN
    - [x] E1) embedding-service (2026-12-11): FastAPI 서비스 8085 / 관리 9085, POST /internal/embeddings, 기동 후 뒤에서 모델 읽기(/readyz), 지표.
          모델 비교(검색어 12개): e5-small 5/12 · e5-base 6/12 · **ko-sroberta 12/12**(메모리 579MB, 글 1개 21ms) → 교체, e5 캐시는 삭제.
          테스트 pytest 41개 통과(API 30 가짜 모델, 실제 모델 11). 실제 실행: uv run → readyz 200(모델 1.5초), curl 정상 200·토큰 없음 401·빈 목록 400·
          관리 포트 health UP·지표 집계·서비스 포트 지표 404. HTTP 측정: 글 1개 중앙 26.6ms(p95 29ms), 32개 578ms, 메모리 584MB,
          "커피" → 아메리카노 0.512 > 스타벅스 0.417 > 라떼 0.412 > 노트북 0.236 > 러닝화 0.132 > 운동화 0.081
    - [x] E2) 쿠폰 벡터 저장 (2026-12-11): V13 coupon_embeddings(vector(768), 쿠폰 CASCADE), coupon은 CouponCreatedEvent만 발행 →
          search/embedding 이 커밋 후 가상 스레드로 계산, 1분 채우기 스케줄러(ShedLock, 없음·모델 다름 32개씩), embedding-service GET /internal/info 추가,
          토큰 없으면 기능 꺼짐, 새 env EMBEDDING_SERVICE_URL. 테스트 중 버그 수정: JDK HttpClient HTTP/1.1 고정(h2c 업그레이드로 POST 끊김).
          테스트: 새 19개(클라이언트 8·통합 7·스키마 4) + 전체 통과(coupon-api 356, llm-service 104, mcp-server 29, web-chat 84, batch 10, Python 44).
          실제 확인: 기존 로컬 쿠폰 7개 기동 38초 뒤 채움, embedding-service 끈 동안 WARN만·coupon-api 정상 → 다시 켜자 1분 안에 채움, 지표 확인.
          수동 확인 O1~O7 통과 (2026-12-13, 브라우저 생성 → 0.26초 뒤 벡터 저장 포함) — docs/manual-check.md 기록표 O 줄.
    - [x] E3) 검색 하이브리드 (2026-12-14): 결과를 만들 때(AI 조건·키워드 검색 둘 다) 검색 단어 → 질문 벡터 → 뜻 점수 ≥ 0.35(임시) 쿠폰 ID →
          조건 AND (키워드 OR 그 ID), 가까운 순이 먼저. 응답에 semantic(USED·UNAVAILABLE·SKIPPED) 추가, 검색어 대기 1초, 지표 event_search_semantic_total.
          embedding-service 문제면 지금 키워드 결과 그대로. 테스트: 새 11개(통합 6·조건 3·클라이언트 2) + 전체 통과(coupon-api 367, llm-service 104, mcp-server 29, web-chat 84, batch 10).
          실제 확인: "커피" → 아메리카노(0.50)·커피 50% 할인, "야식" → 떡볶이·치킨, "운동화" → 러닝화, embedding-service 끄면 UNAVAILABLE·키워드 결과.
          E4 참고: 카페라떼 0.335·스타벅스 0.319 가 0.35 바로 아래. 상세 [design/llm-features.md](design/llm-features.md)의 "검색 하이브리드 (E3)".
    - [x] E4) 평가 세트로 기준값 정하기 (2026-12-15): embedding-service/eval — 쿠폰 40 × 검색어 30 평가 세트, evaluate.py 가 기준값 0.20~0.60 을 재서 report.md.
          키워드만 찾은 비율 0.24 → 하이브리드 0.32 에서 0.73(맞은 비율 0.49, 정답 없는 검색어 엉뚱한 결과 1). **기준값 0.32 로 결정**(놓치지 않기 쪽, 사용자 확인).
          application.yml·EmbeddingProperties 기본값 0.32, 지킴이 tests/test_search_threshold.py(@model, yml 값을 읽어 바닥값 검사).
          테스트: Python 46 통과, coupon-api 검색 테스트 58 통과. 실제 확인: "커피" → 카페라떼 반값(0.365) 새로 나옴, "숙소" → 호텔 숙박, UNAVAILABLE 길 그대로.
          메모: 넓은 말("운동")·짧은 이름 쿠폰이 어디에나 끼는 문제·한 글자 검색어는 기준값으로 못 고침 — 상세 [design/llm-features.md](design/llm-features.md)의 "기준값 평가 (E4)".
    - [ ] E5) Dockerfile(모델 미리 넣기)·compose·k8s·모니터링·문서·수동 확인
      - [x] ① 이미지 (2026-12-16): embedding-service/Dockerfile + .dockerignore — 라이브러리 → 모델 → 코드 순서(코드만 고치면 모델을 다시 받지 않음), 비root, 크기 1.35GB(압축 530MB).
            확인(--network none 컨테이너): 5초 뒤 healthy, 토큰 없음·틀림 401, 정상 200, PC 에서 계산한 벡터와 차이 0, 토큰 환경변수 없으면 기동 실패, docker stop 1초(exit 0).
            메모리 기동 직후 679MB → 긴 글 32개 × 20번 뒤 912MB (k8s 메모리 제한을 정할 때 참고). ONNX Runtime 사용 정보 전송(기본 켜짐) 끔.
            상세 [design/infra.md](design/infra.md)의 "임베딩 서비스 이미지 (E5)".
            취약점 검사(docker scout, 2026-12-16): Critical 0, High 6 → 1 (apt-get upgrade 로 openssl 3·glibc 2 해결). 남은 1건은 perl CVE-2026-148636(수정판 없음, 우리 서비스는 perl 을 안 씀).
      - [x] ② compose (2026-12-16): embedding-service 를 embedding 프로필로 추가 — 127.0.0.1:8085 만 열기, 토큰만 넘김, mem_limit 1536m. Java 코드 변화 없음.
            확인: 평소 up 에는 안 뜸(토큰이 비어도 구성 검사 통과), 토큰을 비우고 켜면 이유를 로그에 남기고 계속 재시작. coupon-api bootRun + 컨테이너로 "야식" → 치킨 쿠폰(semantic USED),
            컨테이너 중지 → UNAVAILABLE·"커피" 키워드 결과 그대로·목록 200, 벡터 1줄을 지우고 다시 켜자 46초 뒤 채워짐. llm-service 는 끈 채라 검색은 모두 FALLBACK 경로로 확인.
            메모: 이날 compose up 때 redis 컨테이너가 두 번 다시 만들어져 데이터가 비었다(원인 모름, 재현 안 됨). compose redis 에 볼륨이 없던 탓 →
            2026-12-17 redis-data 볼륨 추가: down → up, 강제 재생성 뒤에도 값이 남는 것 확인.
      - [x] ③ k8s (2026-12-20): base/embedding-service.yaml(1대, Service 8085, NetworkPolicy) + local-setup.ps1 Secret 2곳 + overlays/aws·aws-setup/teardown 에도 추가.
            설계·메모리 측정은 [design/kubernetes.md](design/kubernetes.md)의 "임베딩 서비스". 확인(로컬 클러스터, http://localhost): 검색 "야식" → 치킨 쿠폰(semantic USED),
            0대 → UNAVAILABLE·"커피" 키워드 결과·목록·상세 200, 벡터 1줄을 지우고 다시 1대 → 7초 뒤 Ready·38초 뒤 채워짐, 토큰 없음·틀림 401, 게이트웨이로는 안 닿음.
            NetworkPolicy 실제 차단과 AWS 쪽은 EKS 에서만 확인 가능 — 아직 안 함.
            메모: 10-1 이전에 만든 로컬 이미지는 /livez·관리 포트가 없어 새 매니페스트로 안 뜬다 → 이미지 7개를 모두 다시 빌드.
      - [x] ④ 모니터링 (2026-12-23): 2026-12-23 결정 — job 을 embedding-service 로 따로(Java 패널·규칙과 안 섞이게, AppDown 만 두 job 을 같이 봄),
            compose 대상은 down_expected(선택 프로필이라 평소 꺼짐). compose prometheus.yml·PodMonitor coupon-rush-embedding, 알림 4개(못 씀·토큰 거절·검색어 느림·메모리, 규칙 18개)
            + promtool 시나리오 6개, 업무 지표 대시보드에 "의미 검색 — 임베딩" 구역(패널 7개). Java·Python 코드 변화 없음.
            확인(compose + coupon-api bootRun): Targets UP, 검색 → used·요청 지표, 틀린 토큰 → EmbeddingUnauthorized, 서비스 stop + 검색 → UNAVAILABLE → EmbeddingUnavailable
            (둘 다 Alertmanager 도착), AppDown 엔 안 나옴, 새 패널 쿼리 모두 값. 클러스터 수집은 다음에 켤 때(monitoring-setup.ps1 다시 실행 → Targets).
            2026-12-26 보강: 다른 PC 에서 따로 만든 같은 작업(미커밋)과 비교해 두 가지만 옮김 — 임베딩 알림에 application 라벨(AppDown 억제가 걸리게),
            EmbeddingErrors(계산 예외) 알림 + promtool 시나리오 1개 → 규칙 19개. 확인은 promtool check·test 까지(실제 억제는 다음에 클러스터 켤 때).
            상세 [design/monitoring.md](design/monitoring.md)의 "임베딩 서비스 모니터링".
      - [ ] ⑤ 문서·수동 확인(manual-check 기록표 — Grafana 화면 눈으로 보기 포함) ← **다음 작업** → E 완료
      - **알려진 점 — 고치지 않기로 함 (2026-12-20)**: 검색 화면은 같은 검색어 결과를 브라우저 메모리(TanStack Query)에 5분간 재사용한다
            (useEventSearch.ts reuseMs — 상세 → 뒤로 때 LLM 비용·한도를 아끼려고). 정상·장애 결과를 구분하지 않아서, embedding-service 가 꺼졌을 때 받은
            결과(semantic UNAVAILABLE)도 남아 복구 뒤 같은 탭에서 다시 검색하면 최대 5분간 옛 결과가 보인다. 새로고침(F5)하면 바로 풀린다 — 장애 시험 때 주의.
            고친다면: UNAVAILABLE 결과만 재사용하지 않게(staleTime 0) + 테스트.
      - **다른 PC에서 E 이어서 할 때** (git 에 없는 것 주의):
        ① infra/.env 에 `EMBEDDING_API_TOKEN` (아무 난수, README 2-6 명령 — PC 마다 달라도 됨. 없으면 embedding-service 가 재시작 반복, coupon-api 는 뜻 검색 꺼짐)
        ② 이미지는 git 에 없다 → `docker compose --profile embedding up -d --build` 또는 README "서비스 이미지 빌드"(처음엔 모델 약 420MB, 몇 분)
        ③ 2026-12-17 이전 compose 를 쓰던 PC 는 첫 `docker compose up` 때 redis 가 볼륨을 붙여 다시 만들어지며 **한 번 비워진다**(정상 — 로그인 다시, 진행 중 쿠폰은
           `POST /api/admin/coupons/{id}/stock/sync`). 쿠폰·발급 기록은 Postgres 라 그대로
        ④ 로컬 쿠폰 벡터가 없어도 coupon-api 가 1분마다 채운다. Python 으로 직접 실행·테스트하려면 CLAUDE.md "새 PC에서 시작하기" 5번(uv)
- [x] 보안 업데이트 (2026-11-25): 프론트 npm audit 7건 → 0건 — axios 1.21.1, react-router-dom 7.18.7, vite 6.4.6, vitest 4.1.12 (아래 프론트 "테스트 메모")
- [x] 보안 검사 (2026-11-26, docker scout — `docker scout cves fs://<bootJar>` / `docker scout quickview <이미지>`, Critical·High 기준)
      ① Gradle: Boot 3.5.16이 3.5.x 마지막 공개판이라 루트 build.gradle에서 버전만 덮어씀 — tomcat 10.1.55 → 10.1.62, jackson 2.21.4 → 2.21.9,
         netty 4.1.135 → 4.1.141, postgresql 42.7.11 → 42.7.15, (kafka-clients 경유) snappy-java 1.1.10.12·lz4-java 1.11.4 제약.
         **Boot를 올리면 이 덮어쓰기를 지울 것.** 남은 것: spring-webmvc 6.2.19 CVE-2026-47884(XsltView)·47890(SSE 조각 렌더링) — 둘 다 안 써서 영향 없음,
         공개 수정판은 Spring 7.0.9+(Boot 4)뿐
      ② 이미지: redis 7.4-alpine(1C/6H, alpine zlib·openssl) → **8.12-alpine**(0C/4H). kafka 3.9.1(9C/85H, 오래된 JRE 기본 이미지)은 **3.9.x 유지 결정**
         (4.4.0은 2C/15H — 메이저 업그레이드라 보류, 8단계 이후 재검토). pgvector pg17(4C/30H) Critical은 전부 gosu(시작 때만 쓰는 Go 바이너리)의 Go stdlib — 새 이미지 없음, 관찰
      ③ Node.js: 이 PC v26.13.0 → 2026-11-10 보안 릴리스 v26.13.1 있음 → 사용자가 직접 업데이트
- [x] 보안 점검 (2026-12-12): 프론트 npm audit High 1건(ws 8.22.1, jsdom 경유·테스트 전용 — pong 무제한 DoS) → `npm audit fix`로 ws 8.23.2, 0건.
      Python 의존성(docker scout fs://embedding-service) 0건, bootJar 5개는 spring-webmvc 2C(위 ①, 영향 없음 재확인)뿐. 테스트 백엔드 630·프론트 175·Python 44 모두 통과
- [x] 8. AWS + Kubernetes 배포 (2026-12-03 완료) — 2026-11-24 결정: Spring Batch보다 먼저, 먼저 로컬 Kubernetes(Docker Desktop)에서 끝까지 동작시킨다(8-0~8-6 완료).
      **2026-11-29 결정: EKS(시드니, 무료 플랜) + DuckDNS + NLB + cert-manager** — 결정·이유·비교·파일·실행 순서·비용은 **docs/aws-deploy.md**.
      데이터 저장소(2026-11-24 결정): Postgres·Redis·Kafka 모두 **클러스터 안**(StatefulSet + PersistentVolume) — 비용이 거의 안 늘고
      로컬 Kubernetes 매니페스트를 그대로 쓴다. 관리형은 11단계(MSK는 비용 때문에 안 함). 같은 도메인 + 리버스 프록시 구조 유지(CORS 없음),
      상세 조회 1초 캐시(D5 대신), /internal/** 은 밖으로 내보내지 않음.
      ⚠ **요금이 나가는 명령(ECR push, eksctl create cluster 등)은 실행 전에 사용자에게 확인받는다.**
      **로컬 Kubernetes 계획 (2026-11-26)**: 매니페스트 = 평범한 YAML + Kustomize(infra/k8s/base + overlays/local, 나중에 overlays/aws, Helm 안 씀),
      이미지 저장소 없음(로컬 이미지, imagePullPolicy IfNotPresent), 입구 = 직접 만든 Nginx(프론트 정적 + 리버스 프록시, Vite 프록시 규칙 이전,
      /internal/** 차단, 상세 1초 캐시) — ingress-nginx는 2026-03 은퇴 발표라 안 씀, Gateway API는 AWS 때 비교. Secret은 `kubectl create secret --from-env-file`(git에 안 올림).
      미리 짚은 문제: OAuth 콘솔에 http://localhost/login/oauth2/code/{제공자} 추가 등록(사용자) + forward-headers-strategy / mcp-server 0.0.0.0 + NetworkPolicy
      (컨테이너 llm-service → mcp-server 제한도 풀림) / 2대면 스케줄러 중복 → ShedLock / 비로그인 검색 한도 IP → 신뢰 프록시 X-Forwarded-For
  - [x] 8-0) 준비 (2026-11-26): `C:\Users\LSJ\.wslconfig`(memory=10GB, processors=8, swap=4GB — PC 15.5GB, 기본값은 절반 7.5GB) → Docker Desktop Kubernetes
        **kubeadm** 방식(노드 docker-desktop, v1.36.1, StorageClass hostpath 기본). ⚠ 처음 켰을 때 kind 방식이었는데 kind는 노드가 숨겨진 컨테이너라
        로컬 이미지를 못 봄(ErrImageNeverPull) → kubeadm으로 바꿈, busybox 로컬 태그 + imagePullPolicy Never로 동작 확인.
        hostpath는 RECLAIMPOLICY Delete — PVC를 지우면 데이터도 지워짐(8-2 주의). Kubernetes는 공부할 때만 켜기(켜 두면 메모리 1~2GB 상시)
  - [x] 8-1) 이미지 (2026-11-26) — [design/infra.md](design/infra.md)의 "서비스 이미지 (8-1)" 메모. coupon-api·mcp-server·web-chat-service Dockerfile(llm-service와 같은 모양) + frontend/Dockerfile(Nginx).
        확인: 5개 빌드, 백엔드 4개를 compose 네트워크(coupon-rush_default)에 붙여 기동 → actuator UP·Docker healthy·사용자 app,
        프론트 /healthz·SPA 경로(/events/3 → index.html)·assets 1년 캐시·index.html no-cache·nginx 사용자·버전 숨김
  - [x] 8-2) 데이터 저장소 (2026-11-26) — [design/kubernetes.md](design/kubernetes.md)의 "로컬 Kubernetes 매니페스트 (8-2)" 메모. Postgres·Redis·Kafka StatefulSet + PVC, local-setup.ps1(Secret·ConfigMap).
        확인: 초기화(pgvector·web_chat DB·web_chat 계정은 coupon_rush 접속 거절), Redis AOF, Kafka 토픽 생성·메시지,
        Pod 3개 삭제 후 재생성·`kubectl delete -k` 후 재적용 모두 데이터 유지(PVC 남음)
  - [x] 8-3) 앱 4개 Deployment (2026-11-26) — [design/kubernetes.md](design/kubernetes.md)의 "로컬 Kubernetes 앱 (8-3)" 메모. 확인(클러스터 안 curl Pod + 시험 회원 2명·직접 서명한 JWT, 끝나고 삭제):
        공개 목록·지난 대화 200, 자연어 검색 AI 조건 COMPLETED 1초, 관리자 생성 → Redis 재고 적재, 발급 202 → COMPLETED 1초, 챗봇 "내 쿠폰" COMPLETED 1초
        (llm-service → mcp-server → coupon-api 내부 API, 링크 http://localhost/events/{id}), 채팅 티켓 200, 일반 회원 → 관리자 403·토큰 없음 401,
        coupon-api Pod 삭제 → 8초 뒤 새 Pod Ready(그동안 다른 앱 정상). **NetworkPolicy는 Docker Desktop에서 지켜지지 않음**([design/kubernetes.md](design/kubernetes.md))
  - [x] 8-4) 입구 Nginx 게이트웨이 (2026-11-26) — [design/kubernetes.md](design/kubernetes.md)의 "게이트웨이 (8-4)" 메모. 브라우저 확인: http://localhost 에서 **카카오·구글 로그인 OK**
        (콘솔에 http://localhost/login/oauth2/code/{제공자} 추가 등록), 클러스터 DB에서 ADMIN 변경 → 새로고침으로 반영. 네이버 로그인은 8-6에서.
        확인(PC → http://localhost): 화면 경로(/, /events/3, /login) index.html, /api → coupon-api, /api/web-chat/rooms → web-chat-service,
        /internal·/actuator는 백엔드에 안 닿음(index.html), 정적 응답 보안 헤더, OAuth redirect_uri = http://localhost/login/oauth2/code/kakao,
        상세 캐시 MISS → HIT → HIT, 발급 202 → COMPLETED 후 상세 남은 수량 반영, X-Forwarded-For 위조 무시(검색 한도 키가 실제 주소),
        WebSocket Origin http://localhost 101 / 다른 출처 403, 티켓으로 STOMP 연결·구독·보내기·받기·지난 대화 저장
  - [x] 8-5) 여러 대 (coupon-api·web-chat-service 2대, ShedLock, rolling update + graceful shutdown) — 2026-11-27 완료.
        브라우저로 보는 채팅 재연결·교체 중 발급 정확성은 8-6에서
    - [x] ShedLock (2026-11-27) — [design/kubernetes.md](design/kubernetes.md)의 "ShedLock (8-5)" 메모. coupon-api @Scheduled 2개(재고 대조 10분 / LLM 타임아웃 정리 30초)를 서버 한 대에서만.
          V10 shedlock 표, JDBC + DB 시계, 잠금 9분 / 25초. 테스트 SchedulerLockTest(6). 클러스터 2대 확인은 replicas 2와 함께
    - [x] replicas 2 + rolling update + graceful shutdown (2026-11-27) — [design/kubernetes.md](design/kubernetes.md)의 "여러 대 (8-5)" 메모. coupon-api·web-chat-service 2대,
          maxSurge 1 / maxUnavailable 0, preStop sleep 10초 + server.shutdown graceful(단계당 20초) + terminationGracePeriodSeconds 45, PDB minAvailable 1.
          확인(부하 중 Pod 삭제, PC → http://localhost): coupon-api 목록 2,582건·채팅 지난 대화 5,742건 실패 0, ShedLock 타임아웃 정리 2분간 5회 모두 한 Pod,
          PUBSUB NUMSUB 2. **preStop 없이도 실패 0**(2회) — 로컬 단일 노드는 Service 제외가 즉시 퍼져서([design/kubernetes.md](design/kubernetes.md)의 "여러 대 (8-5)"). 이 PC 기동이 느려 startup probe 120초 → 300초
  - [x] 8-6) 수동 확인 (docs/manual-check.md "5. 로컬 Kubernetes에서 (8-6)" + 기록표) — 2026-11-28 완료 (K MCP는 선택이라 생략, H 실제 Claude는 여전히 미실행)
    - 2026-11-27 노트북 PC: L 이벤트 채팅, M2~M3 채팅 Pod 하나 삭제·서버 간 전달, M5 ShedLock
    - 2026-11-28 데스크톱 PC: A 로그인·M1 네이버·B·C(C3은 노트북에서)·D·E·F·G·J·M6 브라우저, I 챗봇·M4 무중단 배포는 API(직접 서명한 JWT)
    - **M4에서 게이트웨이 문제 발견·수정**: 조회 약 960건/초를 이어 걸자 85초째부터 502 약 9,950건(교체와 무관) — nginx가 백엔드로 요청마다 새 연결 →
      TIME_WAIT(60초)가 임시 포트 약 2.8만 개를 다 씀(`connect() failed (99: Address not available)`). upstream keepalive로 바꾼 뒤 같은 부하 + rolling update
      5xx 0, TIME_WAIT 약 1만 → 270~400, 처리량 약 1.9배 — [design/kubernetes.md](design/kubernetes.md)의 "게이트웨이 (8-4)"의 keepalive 메모
    - **다른 PC에서 시작할 때**: 클러스터·데이터는 PC마다 따로다(이 PC의 클러스터 DB·회원·이벤트는 옮겨지지 않음). 그 PC에 클러스터가 없으면
      8-0 준비(`%USERPROFILE%\.wslconfig` — PC 메모리에 맞게, Kubernetes 켜기 **kubeadm**) → README "서비스 이미지 빌드" 5개 → local-setup.ps1 → `kubectl apply -k infra/k8s/overlays/local`
      → http://localhost 에서 로그인 → 클러스터 DB에서 `UPDATE users SET role='ADMIN' WHERE id=…` (psql 은 `kubectl exec -n coupon-rush postgres-0 -- psql -U … -d …`).
      **이미 클러스터가 있는 PC는 coupon-api·web-chat-service·frontend 이미지를 다시 빌드**(ShedLock·graceful 설정, 게이트웨이 keepalive) 후 apply + 같은 태그라
      `kubectl rollout restart deploy/{앱}` — V10(shedlock)이 기동 때 적용된다.
      2026-11-27 노트북 PC(i5-8250U, 19.9GB)는 .wslconfig memory=12GB·processors=8, 앱 기동 50~120초(느림 — "여러 대 (8-5)" 메모)
  - [x] 8-7~) AWS EKS 배포 — docs/aws-deploy.md. 2026-11-29: 파일 작성 1~5단계 완료(eksctl 설정, overlays/aws, 게이트웨이 TLS 분리 — 로컬 클러스터 회귀 확인, cert-manager 발급자·인증서,
        aws-setup/teardown 스크립트).
        ⚠ 클러스터는 항상 aws-teardown.ps1로 지운다(바로 eksctl delete 하면 NLB·EBS가 남아 요금).
        PC 준비: AWS CLI·eksctl·Helm(winget), `aws login --region ap-southeast-2`(구글 계정, 임시 자격 증명) — 다른 PC는 같은 설치·로그인 필요
    - [x] **2026-12-02 첫 실제 배포**: eksctl create → aws-setup → https://couponrush.duckdns.org 로그인·관리자 지정(prod 인증서) → aws-teardown(지움).
          만난 문제 9가지와 고침은 docs/aws-deploy.md 7장 — **무료 플랜은 무료 등급 인스턴스만**(t3.large 거절 → 노드 **m7i-flex.large**),
          Windows Docker의 ECR 로그인 실패(임시 DOCKER_CONFIG + authorizationToken 직접), EBS에서 Redis 권한(fsGroup)·Kafka lost+found(하위 폴더),
          cert-manager solver Ingress 웹훅 거절(IngressClass none), NLB cross-zone(DuckDNS IP가 Pod 없는 AZ), 첫 발급 후 gateway 재시작,
          삭제 때 남은 ENI·클러스터 보안 그룹이 VPC 스택 삭제를 막음(teardown이 자동 정리).
          AWS 쪽 파일만 고침(overlays/aws·aws-setup/teardown.ps1·cluster.yaml). 지운 뒤 확인: 클러스터·스택·EC2·EBS·로드밸런서·IP·VPC 0. 인증서 백업 `%USERPROFILE%\.coupon-rush\gateway-tls.json`(prod, 2027-03-02까지). 남은 것: ECR 이미지.
          DB 보기: `kubectl port-forward -n coupon-rush pod/postgres-0 15432:5432` → DBeaver localhost:15432
    - **다른 PC에서 AWS 작업 시작할 때** (git에 없는 것 주의):
      ① `winget install --id Amazon.AWSCLI -e` / `eksctl.eksctl` / `Helm.Helm` → 새 PowerShell 창 → `aws login --region ap-southeast-2`(Enter = 기본 리전, 구글 계정)
      ② **infra/.env에 `DUCKDNS_TOKEN`** (git에 없음 — duckdns.org에 같은 구글 계정으로 로그인하면 화면 위 token, 도메인 couponrush는 이미 등록됨)
      ③ **인증서 백업 `%USERPROFILE%\.coupon-rush\gateway-tls.json`은 처음 만든 PC에만 있다** — 옮기지 않으면 aws-setup이 prod 인증서를 새로 발급한다
         (같은 도메인 주 5회 한도라 가끔은 괜찮음. 개인 키라 메신저·git으로 옮기지 말 것)
      ④ Docker Desktop 실행 → `eksctl create cluster -f infra/eks/cluster.yaml` → `aws-setup.ps1`(이미지 빌드 포함, ECR에 이미지가 있으면 `-SkipBuild`) → 끝나면 `aws-teardown.ps1`
      ⑤ ECR 로그인은 스크립트가 임시 Docker 설정으로 처리 — PC의 ~/.docker/config.json은 그대로 둬도 된다
    - [x] **2026-12-03 확인 (두 번째 배포, `aws-setup -SkipBuild`)** — docs/aws-deploy.md 8장, manual-check 기록표 "AWS EKS (8-7)". 모두 통과 후 aws-teardown:
          manual-check 8-6을 https로(A~J·L·M2~M6, K 생략·H 미실행 — 채팅 wss://, M4 800명 발급 중 rolling update 5xx 0·수량 정확),
          클라이언트 IP 보존(Redis 검색 한도 키 = 실제 공인 IP), NetworkPolicy 실제 차단(llm-service 외 → mcp-server 시간 초과 — 로컬에선 안 지켜졌음),
          preStop 있음/없음 GET·POST 모두 실패 0(노드 2대·초당 6~7건에선 차이 안 드러남 → 설정 유지).
          ⚠ AWS CLI 설치 전에 연 셸은 kubectl이 `exec: executable aws not found` → 새 셸에서
- [x] 9. Spring Batch (2026-12-04 완료) — 2026-11-22 결정: 후보 ①(종료된 이벤트 결과 집계), 별도 모듈 coupon-batch. [design/batch.md](design/batch.md)의 "Spring Batch 계획 (E)"
  - 2026-12-04 결정: 매일 새벽 3시(KST) CronJob, 대상 = 어제(한국 날짜) 끝난 이벤트(Job 파라미터 targetDate). Redis 거절(소진·이미 발급) 수는 집계 안 함
    (Lua가 기록하지 않음 — 발급 경로를 바꾸지 않는다), 실패 사유 표는 issue_requests FAILED(DB 저장 단계)만. ERD: docs/erd/stage9-batch-erd.html
  - [x] E1) V11 통계 표 coupon_stats(이벤트당 1행) / coupon_stats_minutes(분 단위) / coupon_stats_failures(사유별), PK = 이벤트(+분/사유),
        CHECK로 말이 안 되는 결과 거부(발급 > 총 수량, 매진 시각 ↔ 발급 수 불일치 등), coupons FK ON DELETE CASCADE(파생 데이터). 테스트 CouponStatsSchemaTest(11)
  - [x] E2) 배치 계정 coupon_batch(이름 고정): **권한은 coupon-api Flyway V12**(표를 만드는 쪽이 GRANT — 초기화 스크립트 시점엔 통계 표가 없음),
        계정이 없으면 NOLOGIN으로 만들고 CONNECT·batch 스키마(주인 coupon_batch)·발급 3표 SELECT·통계 3표 SELECT/INSERT/UPDATE/DELETE.
        **비밀번호는 infra/postgres/30-coupon-batch-db.sh**(새 env COUPON_BATCH_DB_PASSWORD, compose·local-setup Secret postgres 필수) — 실행마다 LOGIN + 비밀번호를 .env 값으로 맞춤.
        어느 쪽이 먼저 돌아도 됨. ⚠ 배치가 새 표를 읽어야 하면 그 표의 마이그레이션에 GRANT를 함께(ALTER DEFAULT PRIVILEGES 안 씀 — 무관한 표까지 열림).
        기존 볼륨: `docker compose up -d` → `docker exec coupon-rush-postgres sh /docker-entrypoint-initdb.d/30-coupon-batch-db.sh` → coupon-api 재기동(V12).
        테스트 CouponBatchGrantTest(5, 실제 coupon_batch로 접속: 발급 표 읽기만·무관한 표 거부·통계 쓰기·batch에만 CREATE). 초기화 스크립트는 임시 컨테이너로 확인(재실행·비밀번호 변경)
  - [x] E3) coupon-batch 모듈(com.couponrush.batch) — [design/batch.md](design/batch.md)의 "결과 집계 배치 (9단계)" 메모. Job couponResultJob = chunk Step 하나
        (JdbcPagingItemReader 끝난 이벤트 → CouponResultCalculator → CouponResultWriter 지우고 넣기), 파라미터 targetDate(LocalDate),
        실행기 CouponResultJobRunner(기본 = 어제 KST, --targetDate, --rerun, 종료 코드). 자기 Flyway V1 = Spring Batch 5.2.6 표준 표(batch 스키마).
        테스트: CouponResultJobTest(4: 날짜 경계·매진·추이·사유·0건·다시 집계), CouponResultJobRunnerTest(3: 어제·이미 성공·--rerun).
        실제 확인 2026-12-04: 로컬 DB에 bootRun --targetDate=2026-11-07 → 3건 COMPLETED, 같은 날짜 다시 → "이미 성공" 종료 코드 0
  - [x] E4) 실패 지점부터 재시작 — CouponResultRestartTest(2): 이벤트 25개·chunk 10, 15번째 원본 불일치(재고 1·발급 2 → 통계 CHECK)로
        두 번째 묶음 전체 롤백·Job FAILED(앞 10개만 남음) → 원본 고친 뒤 같은 날짜 → 같은 JobInstance 새 실행이 11번째부터(read 15, 앞 10개 job_execution_id 그대로)
        → 3회차는 JobInstanceAlreadyCompleteException, 실행기 종료 코드 1. 멱등(다시 집계)은 E3 CouponResultJobTest, 권한은 coupon-api CouponBatchGrantTest.
        테스트 데이터 도우미 BatchFixtures로 합침. ⚠ @SpringBatchTest는 테스트 클래스의 "StepExecution을 돌려주는 메서드"를 Step 범위 팩토리로 호출한다 — 그런 도우미 금지
  - [x] E5) 이미지 + CronJob (2026-12-04) — [design/batch.md](design/batch.md)의 "결과 집계 배치"의 "배포 (E5)". backend/coupon-batch/Dockerfile(포트·HEALTHCHECK 없음),
        base/coupon-batch.yaml CronJob(0 3 * * * Asia/Seoul, Forbid, startingDeadline 1h, backoffLimit 1, activeDeadline 30m), ConfigMap coupon-batch-config +
        Secret coupon-batch(POSTGRES_DB·COUPON_BATCH_DB_PASSWORD), AWS overlay 이미지·imagePullPolicy·AppImages·teardown 목록.
        + 실행기: **오늘·미래 targetDate 거절(종료 코드 1)** — 진행 중 숫자가 저장되고 그 날짜가 "이미 성공"이 돼 다음 날 실행이 건너뛰어지는 것 방지 (테스트 추가, 10개).
        로컬 클러스터 확인: 기존 PVC에 계정 준비(local-setup → coupon-api 재빌드·rollout(V11·V12) → postgres rollout → 30번 스크립트) → kubectl create job --from=cronjob → Complete 26초, 어제(12-03) COMPLETED
  - [x] E6) 관리자 결과 통계 화면 (2026-12-04) — [design/frontend.md](design/frontend.md)의 "프론트엔드"의 "결과 통계" 메모. coupon-api GET /api/admin/coupons/{id}/stats(통계 표 3개 읽기만, REPEATABLE READ,
        집계 전 aggregated=false, 없으면 404) + 화면 /admin/events/:id/stats(요약 타일·시간대별 발급 막대 SVG·표로 보기·실패 사유 표), 끝난 이벤트 상세에 관리자 링크.
        테스트: CouponStatsApiTest(4), AdminStatsPage.test.tsx(7), utils/stats.test.ts(13).
  - [x] E6 브라우저 수동 확인 2026-12-04 (docs/manual-check.md N1~N5): compose DB 이벤트 9·10·11 — 요약·그래프 툴팁·Tab·표로 보기·실패 사유·관리자 링크·모바일 폭
- [x] 10. 모니터링 — Prometheus + Grafana (2026-12-04 추가, **2026-12-10 완료**) — 10-1~10-4 compose, 10-5a 로컬 클러스터(2026-12-08 결정: kube-prometheus-stack Helm + kube-state-metrics),
      **10-5b AWS EKS 2026-12-10 완료**: values-aws.yaml(node-exporter 켬·gp3), monitoring-setup.ps1 -Target aws, aws-teardown 이 모니터링 EBS 도 삭제.
      EKS 에서 manual-check "AWS 모니터링 (10-5b)" 9개 모두 ✓(동작 확인만): mcp-server 9082 수집(NetworkPolicy 허용 규칙 동작), 차트 기본 Pod CPU·메모리 대시보드 값 나옴,
      node-exporter 노드 대시보드, 알림 AppNoAvailablePods → Alertmanager 도착·해제, teardown 후 AWS 리소스 0(ECR 만).
      2026-12-08 설치·API 확인, 2026-12-09 수동 확인: Grafana 대시보드 2개 값 ✓, AppNoAvailablePods 실제 알림 → Alertmanager 도착·해제 ✓ (manual-check.md 기록표).
      차트 기본 Pod CPU·메모리 대시보드는 Docker Desktop cAdvisor 한계로 로컬 No data → 10-5b(EKS)에서 확인. Grafana 메모리 제한 384Mi → 512Mi(liveness 실패로 재시작됐음).
      단계별 기록·설계·10-5 계획은 [design/monitoring.md](design/monitoring.md)
- [ ] 11. 관리형으로 옮기기 (마지막) — 배포·배치·모니터링이 끝난 뒤
  - [ ] ① 도메인 + ALB + ACM (2026-11-29 결정, docs/aws-deploy.md 6장) — 8단계의 DuckDNS + NLB + cert-manager를 실무에서 가장 흔한 AWS 구성으로 바꿔 보며 비교.
        도메인 구입(싼 TLD 첫해 $1~3, .com 연 $10~15) + Route 53 호스팅 영역(월 $0.50) → ACM 인증서(DNS CNAME 확인) → AWS Load Balancer Controller + ALB(TLS 종료)
        → 게이트웨이 nginx는 http 그대로 + real_ip(set_real_ip_from = VPC 대역, X-Forwarded-For). OAuth 콘솔 콜백을 새 도메인으로. 바뀌는 건 게이트웨이 앞부분뿐
  - [ ] ② Postgres → AWS RDS (2026-11-24 결정). 실무에서 가장 흔한 조합(앱은 Kubernetes, 운영 DB는 관리형)을
        직접 옮겨 보며 차이(백업·접속 설정·비용)를 비교. web_chat 데이터베이스·계정(D6)과 coupon_batch 계정·batch 스키마(9단계)도 함께 옮겨야 한다
