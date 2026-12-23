# Coupon Rush - 선착순 쿠폰/티켓팅 서비스

이 파일에는 모든 작업에 필요한 것만 둔다 — 개요·구조·규칙·작업 방식·인프라·자주 쓰는 명령·주의사항.
기능별 설계 메모는 docs/design/, 진행 상황은 docs/progress.md (아래 "문서 지도").

## 1. 프로젝트 개요

### 목표
대량 동시 요청에서도 정확히 선착순 발급이 되는 쿠폰/티켓팅 서비스.
Redis, 메시지큐, 소셜 로그인, LLM 기능을 단계적으로 적용하는 학습 겸 포트폴리오 프로젝트.

### 기술 스택
- Backend: Spring Boot 3.x, Java 21, Gradle, JPA
- DB: PostgreSQL (pgvector 포함)
- Cache/Lock: Redis
- Message Queue: Kafka
- Auth: Spring Security OAuth2 Client (카카오/네이버/구글) + JWT
- Frontend: React + Vite + TypeScript, TanStack Query
- Infra: Docker Compose (로컬), 8단계에서 AWS EKS 배포 (2026-11-29 결정: EKS 시드니 + DuckDNS + NLB + cert-manager — docs/aws-deploy.md, 11단계에서 도메인 + ALB + ACM)
- LLM: Anthropic 공식 Java SDK (com.anthropic:anthropic-java, llm-service에만). 처음엔 Spring AI 예정이었으나 7단계에서 변경 —
  구조화된 출력·거절(stop_reason=refusal)·사용 토큰·상태코드별 예외를 SDK가 그대로 제공해 재시도·서킷·예산 판정이 정확해서
- 모니터링(10단계): Micrometer + Prometheus + Grafana + Alertmanager
- 임베딩(7단계 E, 2026-12-11): **Python 3.12 + uv**, FastAPI, ONNX Runtime 직접(sentence-transformers·PyTorch 없음), 모델 jhgan/ko-sroberta-multitask(768차원) —
  e5-small·e5-base·ko-sroberta를 같은 검색어로 비교해 선택(docs/design/llm-features.md). 벡터 저장·검색은 coupon-api의 pgvector

### 단계
1 뼈대 + compose → 2 소셜 로그인 + JWT → 3 쿠폰 발급 API(DB) → 4 Redis 재고 차감 → 5 Kafka 비동기 → 6 React 화면 →
7 LLM 기능(문구 생성·자연어 검색·MCP·챗봇) + WebSocket 채팅 → 8 Kubernetes(로컬 → AWS EKS) → 9 Spring Batch(결과 집계) →
10 모니터링 → 11 관리형으로 옮기기(도메인 + ALB + ACM, RDS).
**어디까지 했는지·다음 작업은 [docs/progress.md](docs/progress.md)** — 작업을 시작하기 전에 먼저 읽는다.

## 2. 구조

### 폴더 · 모듈
| 경로 | 역할 | 포트 (서비스 / 관리) |
|---|---|---|
| backend/ | Gradle 멀티모듈 루트 (settings.gradle, gradlew, 공통 설정은 루트 build.gradle의 subprojects) | |
| backend/coupon-api | 핵심 서비스: 회원·인증, 쿠폰·발급, LLM 요청 접수, 자연어 검색, 챗봇 대화, 채팅 티켓, 결과 통계 조회 | 8080 / 9080 |
| backend/llm-service | LLM 호출 전담. Kafka로만 요청을 받음(공개 API 없음), LLM 키 단독 보유, DB 없음 | 8081(헬스만) / 9081 |
| backend/mcp-server | MCP 도구(조회 전용) — 외부 MCP 클라이언트와 챗봇이 씀. coupon-api 공개 REST + 내부 API 호출 | 8082 / 9082 |
| backend/web-chat-service | 이벤트 채팅(WebSocket + STOMP), 자기 데이터베이스 web_chat | 8083 / 9083 |
| backend/coupon-batch | 끝난 이벤트 결과 집계(Spring Batch), 실행 → 종료 프로세스 | 없음 |
| backend/libs/llm-contract | coupon-api ↔ llm-service Kafka 메시지 계약 (순수 Java) | |
| backend/libs/web-chat-contract | 채팅 티켓 Redis 키 규칙·값 (coupon-api ↔ web-chat-service) | |
| embedding-service/ | Python(uv) 임베딩 서비스 — 글 → 벡터만, DB 없음. coupon-api만 부름(X-Internal-Token = EMBEDDING_API_TOKEN) | 8085 / 9085 |
| frontend/ | React + Vite + TS (개발 서버 5173, 이미지는 Nginx 게이트웨이) | 5173 |
| infra/ | docker-compose.yml, .env(.example), postgres/(초기화 스크립트), k8s/(base, overlays/local·aws, 스크립트), eks/, monitoring/ | |
| docs/ | 진행 상황·설계 메모·실험 기록 (아래 문서 지도) | |

관리 포트 = 서비스 포트 + 1000, /actuator/health·/actuator/prometheus만 열림(게이트웨이·Service에 연결하지 않음). probe는 서비스 포트의 /livez·/readyz.

### 서비스 사이 흐름
```
브라우저 ─ (개발: Vite 5173 프록시 / 클러스터: gateway Nginx) ─┬ /api, /oauth2, /login/oauth2        → coupon-api
                                                            └ /api/web-chat/rooms, /ws/web-chat   → web-chat-service
coupon-api ─ Kafka coupon-issue-requests ─▶ coupon-api 컨슈머 (비동기 발급 DB 저장)
coupon-api ─ Kafka llm-requests / llm-chatbot-requests ─▶ llm-service ─ llm-results ─▶ coupon-api
llm-service(챗봇) ─▶ mcp-server ─▶ coupon-api (공개 REST + /internal/**)
coupon-api ─ Redis 티켓 ─▶ web-chat-service ─ Redis pub/sub ─ web-chat-service(다른 서버)
coupon-batch ─▶ Postgres coupon_rush (계정 coupon_batch)
coupon-api ─ HTTP /internal/embeddings ─▶ embedding-service (쿠폰 생성 커밋 후 + 1분 채우기 → coupon_embeddings, 7단계 E)
```
- 데이터 주인: coupon_rush = 쿠폰 도메인(coupon-api가 public 스키마·Flyway, coupon-batch는 batch 스키마 + 발급 표 읽기·통계 표 쓰기),
  web_chat = web-chat-service. llm-service·mcp-server는 DB 없음. **다른 서비스 데이터는 직접 읽지 않고 API·이벤트로만.**

### 패키지
- 패키지 (coupon-api): com.couponrush.{auth, user, coupon, llm, search, chatbot, global(config, error)}
- 구조: backend/coupon-batch/ (9단계) = 결과 집계 Spring Batch, com.couponrush.batch.{config, result, run}
- 그 밖의 모듈: com.couponrush.llmservice / com.couponrush.mcpserver / com.couponrush.webchat (coupon-api의 채팅 티켓도 com.couponrush.webchat)
- 프론트 src/: api/(호출·타입·client 인터셉터·queryKeys·errors) · hooks/ · components/ · pages/ · auth/ · utils/ — 상세 [docs/design/frontend.md](docs/design/frontend.md)

### 문서 지도 — 이 부분을 고치면 먼저 읽는다
| 문서 | 언제 읽나 |
|---|---|
| [docs/progress.md](docs/progress.md) | 작업 시작 전(현재 단계·미정 사항), 단계·기능이 끝났을 때(갱신) |
| [docs/design/coupon-issue.md](docs/design/coupon-issue.md) | coupon-api coupon/**(발급·재고·비동기·대조), resources/redis/*.lua, issue_requests |
| [docs/concurrency-notes.md](docs/concurrency-notes.md) | 발급 방식·동시성 실험·측정 결과 (단계마다 결과 추가) |
| [docs/design/auth.md](docs/design/auth.md) | coupon-api auth/·user/·SecurityConfig, 프론트 auth/·api/client.ts·tokenStore |
| [docs/design/llm.md](docs/design/llm.md) | libs/llm-contract, coupon-api llm/, llm-service 전반(처리기·Anthropic·캐시·예산) |
| [docs/design/llm-features.md](docs/design/llm-features.md) | 자연어 검색(search/, FakeEventSearch), 의미 검색·embedding-service, 챗봇(chatbot/), mcp-server |
| [docs/design/web-chat.md](docs/design/web-chat.md) | web-chat-service, libs/web-chat-contract, coupon-api webchat/(티켓) |
| [docs/design/batch.md](docs/design/batch.md) | coupon-batch, 통계 표(V11)·배치 계정 권한(V12) |
| [docs/design/frontend.md](docs/design/frontend.md) | frontend/ (화면 흐름·기능별 화면·폴링·테스트 메모) |
| [docs/design/infra.md](docs/design/infra.md) | docker-compose.yml, Dockerfile, 이미지 버전 |
| [docs/design/kubernetes.md](docs/design/kubernetes.md) | infra/k8s/ (매니페스트·앱·게이트웨이 nginx·ShedLock·여러 대) |
| [docs/aws-deploy.md](docs/aws-deploy.md) | infra/eks/, infra/k8s/aws*, AWS 배포 |
| [docs/design/monitoring.md](docs/design/monitoring.md) | infra/monitoring/, infra/k8s/monitoring*, *Metrics 클래스, 관리 포트 |
| [docs/manual-check.md](docs/manual-check.md) | 수동 확인 절차·기록표 (브라우저·클러스터·AWS) |
| [docs/kafka-study-notes.md](docs/kafka-study-notes.md) | Kafka 개념 정리 (토픽·그룹·오프셋 커밋) |
| README.md | 실행 방법·환경변수 표·이미지 빌드·로컬 Kubernetes·AWS 실행 명령 |

## 3. 코드 스타일과 규칙

### 구조 · 이름
- **패키지 구조 = 기능 우선(package-by-feature), 기능 안에서 계층(Controller → Service → Repository)**. 모든 모듈 같은 규칙 —
  입구(HTTP 컨트롤러 / STOMP 컨트롤러 / MCP 도구 / Kafka 리스너)는 프로토콜만, 업무 흐름은 Service. mapper 없음(JPA Repository가 그 자리).
  2026-11-21 정리: web-chat-service에 WebChatService, mcp-server에 event/EventQueryService를 분리 (llm-service는 이미 Consumer → Processor/Orchestrator).
- 패키지는 기술(redis)이 아니라 역할로 나눈다. 형제 기능 사이 의존 금지 — 규칙은 ArchitectureTest(ArchUnit)가 검사한다.
- **이름 규칙 (2026-11-21)**: AI 챗봇 = **chatbot**(패키지 chatbot, 클래스 Chatbot*, API /api/chatbot/**, 테이블 chatbot_*, 코드 CHATBOT_*),
  사람끼리 WebSocket 채팅 = **webChat**(모듈 web-chat-service, 패키지 webchat, 클래스 WebChat*, 코드 WEB_CHAT_*, 설정 app.web-chat, 연결 /ws/web-chat).
  그냥 "chat"은 쓰지 않는다 (둘이 섞여서 D2 티켓 API가 챗봇 경로 /api/chat/** 와 겹칠 뻔함). 이전 이름 chat_* 테이블은 V9로, 계약은 SCHEMA_VERSION 2로 바꿈.
- Gradle 멀티모듈 (7단계): backend/가 루트(settings.gradle, gradlew, 공통 설정은 루트 build.gradle의 subprojects).
  모듈 의존성은 각 모듈 build.gradle에. 실행·테스트 명령은 backend/에서 `:coupon-api:bootRun`처럼 모듈을 지정한다
  (`--tests` 필터는 모든 모듈에 걸리므로 모듈 지정 필수). bootRun·test의 작업 폴더는 모듈 폴더 → .env는 ../../infra/.env.
  모듈 간 공유는 계약 모듈만(libs:llm-contract, libs:web-chat-contract) — 엔티티·보안·에러 코드는 공유하지 않는다.
- Spring Boot 3.5.16 고정: Spring Initializr가 4.x만 제공해서 Wrapper만 받고 build.gradle에서 수동 지정.
  Gradle Wrapper는 Boot 3.5 호환을 위해 8.14.3.

### 공통 코드 규칙
- 현재 시각은 Clock Bean(ClockConfig)으로 주입 → 테스트에서 시간 고정.
- 에러 응답은 {"code","message"} (global/error: ErrorCode, BusinessException, GlobalExceptionHandler).
  @Valid 실패·JSON 형식 오류·경로 타입 오류는 400 INVALID_INPUT.
- 비밀키, Client Secret은 코드에 넣지 않고 환경변수(.env)로 관리한다. .env는 .gitignore에 포함한다.
  새 환경변수를 추가하면 infra/.env.example과 README.md 환경변수 표도 함께 갱신한다.
- 접속 정보/비밀값은 infra/.env 하나로 관리. docker-compose와 Spring(application.yml의
  spring.config.import: optional:file:../../infra/.env[.properties], 작업 폴더 backend/coupon-api 기준)이 같은 파일을 읽는다. .env는 기동 시에만 읽음.
- 소셜 로그인은 OAuth2UserInfo 추상화로 제공자 차이를 흡수한다.
- 실패를 예외 대신 결과로 돌려주는 곳: LLM 실패 = FAILED 결과(예외 → Kafka 재시도 = 비용 반복), MCP 도구 실패 = isError 결과, 검색의 LLM 문제 = FALLBACK.

### 발급 핵심 경로 (상세 [coupon-issue.md](docs/design/coupon-issue.md))
- 쿠폰 발급 핵심 경로에는 LLM 호출을 절대 넣지 않는다.
- Redis 판정은 반드시 Lua 하나로 (GET 후 DECR 분리 금지 — check-then-act). 스크립트에는 O(1) 명령만.
- 불변식 `Redis 남은 재고 + DB 발급 행 = 총 수량`, `Redis issued Set = DB 발급 userId 집합` — 새 기능이 깨지 않는지 테스트로 확인.
- Redis 장애 시 DB 방식으로 자동 전환하지 않는다. 초과 발급은 DB 제약(유니크·조건부 UPDATE·CHECK)이 최종 차단.
- 컨슈머: 오프셋은 DB 커밋 성공 후에만, 영구 실패는 FAILED 먼저 기록 → 그다음 Redis 보상, 보상은 requestId 기준 1회(멱등).

### 보안
- **URL에 토큰을 싣지 않는다.** access는 JS 메모리에만, refresh는 HttpOnly 쿠키(Path=/api/auth, SameSite=Strict).
- 같은 출처 + 리버스 프록시 구조 유지 — 백엔드에 CORS 설정을 추가하지 않는다.
- /internal/**(서비스 간 API, X-Internal-Token)·/actuator/**·mcp-server는 밖(게이트웨이·Vite 프록시)으로 내보내지 않는다.
- 누구인지는 HTTP 헤더·티켓으로만 정한다 — MCP 도구 인자·메시지 바디로 회원 ID를 받지 않는다(프롬프트 인젝션·사칭 방지).
- 답·메시지 본문은 글자로만 그린다 (dangerouslySetInnerHTML 금지).

### 메시지 계약 (Kafka · Redis 공유 값)
- 필드는 **추가만** (@JsonIgnoreProperties(ignoreUnknown=true)). 이름 변경·삭제·의미 변경은 SCHEMA_VERSION을 올린다.
- 레코드 compact 생성자가 규칙을 검사 → 깨진 메시지는 읽는 순간 예외. 필드 이름은 LlmContractJsonTest가 고정.
- enum 값 추가는 구버전 소비자에서 역직렬화 실패(→ DLT) → **소비자(llm-service)부터 배포**.

### 지표 (10단계, 상세 [monitoring.md](docs/design/monitoring.md))
- 태그는 정해진 값만(결과·사유·종류) — **쿠폰·회원·방 ID 금지**(값마다 시계열). 모델이 지어낸 도구 이름 같은 열린 값은 other로.
- 카운터는 기동 때 모든 태그 값으로 미리 만든다 (0이 보이고 increase() 첫 1건 누락이 없다).

### 테스트
- Testcontainers로 compose와 동일한 이미지를 띄워 검증한다 (Docker 실행 필요, 실행 중인 앱/로컬 DB와 무관).
- 통합 테스트는 @IntegrationTest 메타 애너테이션 사용 (더미 비밀값 고정 + 컨텍스트 캐시 공유).
- 테스트는 각자 만든 데이터를 @AfterEach에서 정리한다 (issue_requests → coupon_issues → coupons → users 순서, FK 때문.
  Redis는 event:*, issue-request:*, refresh:*). 쿠폰 테스트는 ConcurrencyTestSupport.cleanUp 사용 —
  컨슈머가 남은 메시지를 처리할 때까지(PENDING 키가 없어질 때까지, 최대 15초) 기다린 뒤 지운다.
  챗봇이 있으면 chatbot_sessions → llm_requests → users 순서.
- @IntegrationTest는 가짜 embedding-service(FakeEmbeddingServer, WireMock)를 함께 띄우고 쿠폰 벡터 기능을 켠다(채우기 스케줄러는 끔).
  스텁이 없으면 404 → "임베딩 못 씀" WARN 만 남고 결과는 같다. coupon_embeddings 는 쿠폰 CASCADE 라 정리 순서에 안 넣어도 된다.
- 비동기 결과는 Awaitility로 기다린다 (Thread.sleep 금지, 단 "두 번째 메시지가 처리될 시간" 같은 부정 검증은 예외).
- 쿠폰 테스트에서 쿠폰을 만들 때는 ConcurrencyTestSupport.saveAndLoad/saveOpenCoupon으로 Redis에도 적재한다
  (IssueStrategy 파라미터 테스트에 REDIS가 포함되므로).
- 프론트: Vitest + Testing Library + jsdom. 실제 소셜 로그인·실제 Claude API는 자동 테스트하지 않는다(수동 확인, WireMock).

### DB / Flyway
- 스키마는 Flyway로만 변경한다 (backend/coupon-api/src/main/resources/db/migration/V{n}__설명.sql).
  ddl-auto: validate — 엔티티와 스키마가 다르면 기동 실패. 이미 적용된 마이그레이션 파일은 수정하지 않고 새 버전을 추가한다.
- enum(OAuth2Provider, Role)에 값을 추가하면 CHECK 제약(users_provider_check, users_role_check)을
  바꾸는 마이그레이션도 추가해야 한다. 빠뜨리면 FlywayMigrationTest가 실패한다.
- web-chat-service·coupon-batch는 자기 Flyway(각 모듈 db/migration, V1부터). 배치가 새 표를 읽어야 하면 그 표의 coupon-api 마이그레이션에 GRANT를 함께.
- Flyway 도입 전(ddl-auto: update 시절)에 만들어진 로컬 DB는 "non-empty schema without schema history table"로
  기동이 실패한다. 로컬 테스트 데이터뿐이므로 DROP TABLE users; 후 재기동하면 V1부터 적용된다.

### 프론트
- **서버 데이터는 TanStack Query로만** (useState에 서버 응답을 복사하지 않는다). 키는 api/queryKeys.ts에서만. 로딩·에러·빈 상태는 components/QueryState.
- **에러 메시지는 api/errors.ts에서만** — 백엔드 ErrorCode / FAILED 사유와 1:1.
- 화면 경로는 src/routes.ts에 모으고, 프록시 규칙과 겹치지 않게(routes.test.ts가 검사). 프록시 규칙을 바꾸면 vite.config.ts와 게이트웨이 nginx를 함께.
- 상태는 서버 데이터(mutation + query)에서 계산한다. 연타 방지는 useRef(inFlight).

## 4. 작업 방식
- 한 번에 한 기능만 구현하고, 구현 후 테스트 코드를 함께 작성한다.
- 코드 변경 시 왜 그렇게 설계했는지 간단히 설명해준다.
- 시작 전: docs/progress.md에서 현재 단계·미정 사항 확인 → 위 문서 지도에서 고칠 부분의 설계 문서를 읽는다. 미정 사항은 먼저 사용자에게 묻는다.
- 끝나면: docs/progress.md 갱신(무엇을 했고 어떻게 확인했는지) + 설계 내용은 해당 docs/design 문서에. CLAUDE.md는 구조·규칙·인프라·명령·주의사항이 바뀔 때만 고친다.
  같은 커밋에 넣는다 (여러 PC에서 이어서 작업하기 위함).
- 브라우저·클러스터 수동 확인은 docs/manual-check.md 절차대로 하고 기록표에 남긴다.
- **커밋은 허락 후**: 구현이 끝나도 커밋 전에 요약을 보여 주고 확인받는다.
- **pull·push는 허락 후**: "sync"·"비교" 요청은 차이만 보여 주고 pull·push는 확인받는다.
- **요금이 나가는 명령(ECR push, eksctl create cluster 등)은 실행 전에 사용자에게 확인받는다.**

## 5. 인프라

### 로컬 compose (infra/docker-compose.yml)
| 서비스 | 이미지 | 주소 | 비고 |
|---|---|---|---|
| postgres | pgvector/pgvector:pg17 | localhost:5432 | DB coupon_rush + web_chat(전용 계정), 계정 coupon_batch. 초기화 infra/postgres/*.sh(빈 볼륨 첫 생성 때만) |
| redis | redis:8.12-alpine | localhost:6379 | 데이터 redis-data 볼륨 |
| kafka | apache/kafka:3.9.1 (KRaft 단일 노드) | localhost:9092 (컨테이너끼리 kafka:29092) | 데이터 KAFKA_LOG_DIRS 볼륨, 힙 512m |
| llm-service (프로필 llm) | 직접 빌드 | 포트 없음 | 호스트 bootRun과 둘 중 하나만 |
| embedding-service (프로필 embedding) | 직접 빌드 (모델 포함) | 127.0.0.1:8085 | 호스트 `uv run` 과 둘 중 하나만, 메모리 700~900MB |
| prometheus · grafana · alertmanager (프로필 monitoring) | prom/prometheus v3.16.0 · grafana 13.3.2 · alertmanager v0.35.1 | 127.0.0.1:9090 · 3000 · 9093 | 호스트 bootRun 앱의 관리 포트 수집 |
- 상세(Kafka 리스너·이미지 선택·서비스 이미지 Dockerfile): [docs/design/infra.md](docs/design/infra.md)

### 로컬 Kubernetes (Docker Desktop, **kubeadm** 방식)
- 매니페스트 = 평범한 YAML + Kustomize: infra/k8s/base + overlays/local(·aws). 앱·데이터 저장소엔 Helm 안 씀(모니터링만 Helm). 네임스페이스 coupon-rush.
- 데이터 저장소: Postgres·Redis(AOF)·Kafka StatefulSet + PVC. 주소 postgres:5432, redis:6379, kafka-0.kafka.coupon-rush.svc.cluster.local:9092.
- 앱: coupon-api·web-chat-service 2대(rolling update + graceful shutdown + PDB, 스케줄러는 ShedLock), llm-service·mcp-server·embedding-service 1대, coupon-batch CronJob(매일 03:00 KST).
  설정은 base/kustomization.yaml configMapGenerator(application.yml을 환경변수로 덮어씀), 비밀값은 local-setup.ps1이 .env에서 앱마다 Secret.
- 입구: gateway(프론트 이미지 = 정적 파일 + Nginx 리버스 프록시) Service LoadBalancer → **http://localhost**. 상세 조회 1초 캐시, 백엔드 keepalive.
- 데이터는 compose와 따로다(PC마다도 따로). 상세 [docs/design/kubernetes.md](docs/design/kubernetes.md)

### AWS
- EKS(시드니, 무료 플랜, 노드 m7i-flex.large) + DuckDNS + NLB + cert-manager → https://couponrush.duckdns.org. **평소에는 클러스터가 없다**(공부할 때만 만들고 지움).
- 결정·파일·실행 순서·비용·만난 문제: [docs/aws-deploy.md](docs/aws-deploy.md). 다른 PC에서 시작할 때 필요한 것(git에 없는 DUCKDNS_TOKEN·인증서 백업)은 docs/progress.md 8단계.

### 모니터링
- 앱 4개가 관리 포트(9080~9083) /actuator/prometheus로 내보냄(coupon-batch 제외) + embedding-service 9085(같은 경로, **job은 embedding-service로 따로** — Java 패널·규칙과 안 섞이게).
  compose `monitoring` 프로필로 수집·대시보드·알림. compose의 선택 프로필 대상(mcp-server·embedding-service)은 `down_expected: "true"`로 AppDown에서 뺀다.
- 대시보드는 infra/monitoring/grafana/dashboards/*.json 파일이 기준(화면에서 고치면 Export해서 옮김), 알림 규칙 rules/coupon-rush.rules.yml(+ promtool 테스트).
- 클러스터(10-5): **kube-prometheus-stack Helm**(네임스페이스·릴리스 monitoring, 차트 버전은 monitoring-setup.ps1) + kube-state-metrics. node-exporter·컨트롤 플레인 수집은 끔(infra/k8s/monitoring/values-local.yaml).
  우리 앱은 PodMonitor 2개(포트 이름 management, relabel 로 job=spring-apps 또는 embedding-service·application) → 대시보드·규칙을 compose 와 같은 파일로. 원본은 infra/monitoring/ 하나 — monitoring-setup.ps1 이 Secret·ConfigMap·PrometheusRule 로 넣는다.
  상세 [docs/design/monitoring.md](docs/design/monitoring.md)

## 6. 자주 쓰는 명령 (PowerShell 기준)
자세한 순서·환경변수는 README.md.

### 로컬 서버 실행
- 인프라: `cd infra; docker compose up -d` (Postgres 5432, Redis 6379, Kafka 9092)
- coupon-api: `cd backend; .\gradlew :coupon-api:bootRun` → 8080 (infra/.env를 읽음)
- 프론트 실행: `cd frontend; npm install; npm run dev` → http://localhost:5173 (백엔드 bootRun 8080이 먼저 떠 있어야 함)
- llm-service 실행(선택, 문구 생성용): 컨테이너 `cd infra; docker compose --profile llm up -d --build` (로그 `docker logs -f coupon-rush-llm-service`)
  또는 호스트 `cd backend; .\gradlew :llm-service:bootRun` → 8081 (fake 제공자). 둘 중 하나만
- MCP 서버 실행: `cd backend; .\gradlew :mcp-server:bootRun` → http://localhost:8082/mcp (coupon-api 8080이 떠 있어야 도구가 동작)
- 채팅 서버 실행: `cd backend; .\gradlew :web-chat-service:bootRun` → ws://localhost:8083/ws/web-chat (Redis·Postgres의 web_chat 데이터베이스 필요 — 처음 한 번 README 2-3의 20-web-chat-db.sh. 보내기는 coupon-api 티켓으로 연결한 회원만, 화면은 이벤트 상세의 채팅 — Vite 프록시 경유)
  두 번째 서버: `.\gradlew :web-chat-service:bootRun --args="--server.port=8084"`
- 임베딩 서비스 실행(선택, 7단계 E): 컨테이너 `cd infra; docker compose --profile embedding up -d --build` 또는 호스트 `cd embedding-service; python -m uv run embedding-service` → 8085(관리 9085, 컨테이너는 안 엶). 둘 중 하나만. infra/.env의 EMBEDDING_API_TOKEN 필요,
  처음엔 모델 약 420MB를 Hugging Face 캐시에 받음. 테스트 `python -m uv run pytest` (실제 모델 없이: `-m "not model"`)
- 결과 집계 배치 실행: `cd backend; .\gradlew :coupon-batch:bootRun --args="--targetDate=2026-11-07"` (인자 없으면 어제 KST, 다시 집계는 `--rerun`. COUPON_BATCH_DB_PASSWORD·coupon-api V12 필요)
- 동기/비동기 바꾸기: `.env`에 `COUPON_ISSUE_MODE=sync` (기본 async) → bootRun 재시작
- 실제 서버에서 방식 바꾸기(sync 모드일 때): `.env`에 `COUPON_ISSUE_STRATEGY=redis` 등 → bootRun 재시작
  (진행 중인 쿠폰은 바꾼 뒤 `POST /api/admin/coupons/{id}/stock/sync`)
- 로컬 관리자 만들기: `UPDATE users SET role='ADMIN' WHERE id=?;` → `/api/auth/refresh`로 새 access token (role은 DB에서 다시 읽음)

### 빌드 · 테스트
- 전체 테스트: `cd backend; .\gradlew test` (모든 모듈). 한 모듈만: `.\gradlew :coupon-api:test`
- 동시성 테스트만: `.\gradlew :coupon-api:test --tests "com.couponrush.coupon.CouponIssueConcurrencyTest" --rerun`
  → 결과 숫자: `coupon-api\build\reports\tests\test\classes\com.couponrush.coupon.CouponIssueConcurrencyTest.html` 의 Standard output
- 방식별 성능 비교: `.\gradlew :coupon-api:benchmark` (@Tag("benchmark"), 기본 test에서 제외, 전체 약 12분)
  → `coupon-api\build\benchmark\coupon-issue-strategies.md` (재고 100/1000), `coupon-api\build\benchmark\coupon-issue-scale.md` (1k/10k/중복 요청),
    `coupon-api\build\benchmark\coupon-issue-async.md` (동기 vs 비동기 응답/완료 시간, 파티션·컨커런시 — 약 4분)
  하나만: `.\gradlew :coupon-api:benchmark --tests "com.couponrush.coupon.AsyncIssueBenchmarkTest"`
  ⚠ AsyncIssueBenchmarkTest는 테스트용 브로커의 토픽 파티션을 6으로 늘린다 (benchmark JVM 안에서만, 컨테이너는 실행마다 새로 뜸)
- 프론트 테스트 / 빌드: `npm test` / `npm run build` (tsc 타입 검사 + vite build)
- 임베딩 서비스 테스트: `cd embedding-service; python -m uv run pytest` (Python 쪽은 Gradle과 따로 — `gradlew test`에 안 들어감)
- 서비스 이미지 빌드(저장소 루트): `foreach ($m in 'coupon-api','llm-service','mcp-server','web-chat-service','coupon-batch') { docker build -f "backend/$m/Dockerfile" -t "coupon-rush/${m}:local" backend }`
  + `docker build -t coupon-rush/frontend:local frontend` + `docker build -t coupon-rush/embedding-service:local embedding-service`(모델 포함 1.35GB)

### Kubernetes (로컬)
- 시작: `powershell -ExecutionPolicy Bypass -File infra/k8s/local-setup.ps1` → `kubectl apply -k infra/k8s/overlays/local` → `kubectl get pods -n coupon-rush`
- 같은 `:local` 태그로 다시 빌드했거나 `.env`를 바꿨으면(local-setup 다시 실행 후): `kubectl rollout restart deploy/{앱} -n coupon-rush` (전부는 `deploy`만)
- 내리기: `kubectl delete -k infra/k8s/overlays/local` (데이터는 PVC에 남음). 데이터까지: `kubectl delete pvc -n coupon-rush --all`
- psql: `kubectl exec -it postgres-0 -n coupon-rush -- psql -U <POSTGRES_USER> -d <POSTGRES_DB>` / DB 도구: `kubectl port-forward -n coupon-rush pod/postgres-0 15432:5432`
- Kafka 도구: `kubectl exec kafka-0 -n coupon-rush -- /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list`
- MCP 클라이언트로 붙기: `kubectl port-forward -n coupon-rush svc/mcp-server 8082:8082`
- 배치 손으로: `kubectl create job --from=cronjob/coupon-batch coupon-batch-manual-1 -n coupon-rush` → `kubectl logs -n coupon-rush job/coupon-batch-manual-1`
  (날짜 지정은 `--dry-run=client -o yaml`로 뽑아 args에 `--targetDate=…` 추가 후 apply)
- AWS(요금 — 실행 전 확인): `eksctl create cluster -f infra/eks/cluster.yaml` → `powershell -ExecutionPolicy Bypass -File infra/k8s/aws-setup.ps1`(이미지 그대로면 `-SkipBuild`)
  → 끝나면 `powershell -ExecutionPolicy Bypass -File infra/k8s/aws-teardown.ps1`

### 모니터링
- `cd infra; docker compose --profile monitoring up -d` (끄기 `docker compose --profile monitoring stop`) → Grafana http://localhost:3000 (admin / GRAFANA_ADMIN_PASSWORD),
  Prometheus http://localhost:9090 (Status → Targets, /alerts), Alertmanager http://localhost:9093
- 설정을 바꾸면 `curl.exe -X POST http://localhost:9090/-/reload` (Alertmanager는 9093)
- 알림 규칙 테스트: README 2-5의 promtool 명령
- 클러스터(10-5): `powershell -ExecutionPolicy Bypass -File infra/k8s/monitoring-setup.ps1` (설치·갱신, 대시보드·규칙을 고친 뒤에도. EKS는 `-Target aws` — values-aws.yaml 덧붙임) →
  `kubectl port-forward -n monitoring svc/monitoring-grafana 3000:80` / `svc/monitoring-kube-prometheus-prometheus 9090` / `svc/monitoring-kube-prometheus-alertmanager 9093`.
  지우기 `helm uninstall monitoring -n monitoring; kubectl delete -k infra/k8s/monitoring`

### 데이터 보기
- 수동 확인 절차: docs/manual-check.md (로그인·발급·관리자·AI 문구·장애 격리·예산·모바일, 기록표 포함)
- 하루 LLM 사용량: `docker exec coupon-rush-redis redis-cli HGETALL "llm:usage:$((Get-Date).ToString('yyyyMMdd'))"`
- Kafka 토픽/컨슈머 보기:
  `docker exec coupon-rush-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic coupon-issue-requests`
  `docker exec coupon-rush-kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group coupon-issue-consumer`
  (CURRENT-OFFSET = 커밋된 오프셋, LAG = 아직 처리·커밋 안 된 메시지 수)
- DLT 메시지 보기:
  `docker exec coupon-rush-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic coupon-issue-requests.DLT --from-beginning --property print.headers=true --timeout-ms 5000`
- Redis 재고 보기: `docker exec coupon-rush-redis redis-cli GET "event:{1}:stock"` / `SCARD "event:{1}:issued"`
- Redis 키 보기: `docker exec coupon-rush-redis redis-cli --scan --pattern "refresh:*"`
- 채팅 서버 간 구독 수: `docker exec coupon-rush-redis redis-cli PUBSUB NUMSUB web-chat:messages`
- psql 접속: `docker exec -it coupon-rush-postgres psql -U coupon -d coupon_rush`
- 로컬 쿠폰 초기화: `TRUNCATE coupon_issues, coupons RESTART IDENTITY;`
- 기본 방식이 REDIS라서, Redis 적재 기능 이전(4단계 전)에 만든 로컬 쿠폰은 발급 시 503 → `POST /api/admin/coupons/{id}/stock/sync` 한 번
- curl은 `curl.exe`로 (PowerShell 5.1의 curl은 Invoke-WebRequest 별칭). JSON 바디는 파일로:
  `[IO.File]::WriteAllText("$PWD\body.json", $json)` 후 `--data-binary "@body.json"`

### 새 PC에서 시작하기
1. Java 21, Docker Desktop, Git 설치 (Gradle은 gradlew가 받음)
2. git clone https://github.com/lsj199608/coupon-rush.git
3. infra/.env.example → infra/.env 복사 후 값 채우기 (.env는 git에 없음, 변수 설명은 README.md "환경변수")
4. git config --global user.name / user.email 설정
5. 확인: cd infra && docker compose up -d → cd ../backend && ./gradlew test (모든 모듈)
   프론트: Node.js 20 이상 설치 → cd frontend && npm install && npm test
   임베딩 서비스(선택): Python 3.12 → `python -m pip install --user uv` → cd embedding-service && python -m uv run pytest
6. 기존 로컬 DB가 Flyway 도입 전 것이면 위 "3. 코드 스타일과 규칙 > DB / Flyway"대로 정리
7. 기존 compose 볼륨이면 초기화 스크립트를 직접 1회: `docker exec coupon-rush-postgres sh /docker-entrypoint-initdb.d/20-web-chat-db.sh` / `30-coupon-batch-db.sh`
8. Kubernetes·AWS를 이 PC에서 처음 쓰면 docs/progress.md 8단계의 "다른 PC에서 시작할 때" 두 항목(.wslconfig·kubeadm, AWS CLI·DUCKDNS_TOKEN·인증서 백업)

## 7. 주의사항
상세 이유는 괄호 안 문서에 있다.

### Windows · PowerShell · 이 PC
- PowerShell 5.1 스크립트는 **BOM 있는 UTF-8**로 저장 — 없으면 한글 리터럴이 깨진다.
- `kubectl exec -i`에 한글을 파이프하면 ?로 깨짐 → `$OutputEncoding = New-Object Text.UTF8Encoding($false)`. 스크립트에서 한글 파일을 `kubectl create … --dry-run -o yaml | kubectl apply` 로 넘기지 않는다(지우고 다시 만들기·UTF-8 임시 파일 — monitoring-setup.ps1). Git Bash에서 kubectl exec에 컨테이너 경로를 넘길 땐 `MSYS_NO_PATHCONV=1`.
- .sh 파일은 LF(.gitattributes) — CRLF면 컨테이너 sh가 실패.
- **메모리**: 이 PC(15.5GB)에서 클러스터 + compose + bootRun 동시 실행은 메모리 부족(bootRun 강제 종료) → 클러스터를 켜는 동안 compose를 내린다. Kubernetes는 공부할 때만 켠다.
- AWS CLI 설치 전에 연 셸은 kubectl이 `exec: executable aws not found` → 새 셸에서.

### 빌드 · 배포
- 루트 build.gradle에서 tomcat·jackson·netty·postgresql 등 버전을 덮어쓴다(보안) — **Boot를 올리면 이 덮어쓰기를 지울 것** (progress.md "보안 검사").
- 새 모듈을 추가하면 **모든 Dockerfile에 그 build.gradle COPY 한 줄** (settings.gradle이 모든 모듈을 include) (infra.md).
- 계약(llm-contract)이나 llm-service 코드가 바뀌면 compose는 `--build`로 다시 빌드 — 옛 이미지는 새 enum을 못 읽어 DLT → TIMEOUT (infra.md).
- 같은 `:local` 태그로 다시 빌드한 이미지는 Pod가 자동으로 안 바뀐다 → `kubectl rollout restart`.
- 호스트 bootRun과 llm-service 컨테이너를 동시에 켜지 않는다(같은 컨슈머 그룹).
- **AWS 클러스터는 항상 aws-teardown.ps1로 지운다** — `eksctl delete cluster`로 바로 지우면 NLB·EBS가 남아 요금. 무료 플랜은 무료 등급 인스턴스만 (aws-deploy.md).
- compose `${VAR:?}`는 꺼진 프로필 서비스까지 검사해 평소 `compose up`을 멈춘다 → 프로필 전용 비밀값은 `:-` + 컨테이너 쪽 검사 (monitoring.md).

### Kubernetes
- **Namespace를 kustomization에 넣지 않는다** — `delete -k`가 네임스페이스와 PVC를 지우고, hostpath는 데이터까지 지운다 (kubernetes.md).
- 모든 Pod에 `enableServiceLinks: false` — Service 이름 환경변수(KAFKA_PORT 등)가 이미지·앱 설정을 깨뜨린다.
- NetworkPolicy는 Docker Desktop에서 지켜지지 않는다(EKS는 지킴 — 관리 포트 수집 등 허용 규칙을 빠뜨리면 AWS에서만 막힘).
- 게이트웨이 nginx: location 안에 proxy_set_header/add_header가 하나라도 있으면 바깥 것을 물려받지 않는다 → snippets include. Connection 헤더는 한 곳에서만.
  keepalive_timeout은 Tomcat 유휴 제한(60초)보다 짧게. 게이트웨이 이미지는 클러스터 밖 docker run으로 안 뜬다.
- Kafka 주소가 클러스터 DNS라 PC에서 접속 불가 → kubectl exec.

### 데이터 · DB
- **shedlock 줄을 DELETE 하지 말 것** — 그 서버는 재시작 전까지 작업을 건너뛴다. 풀려면 lock_until을 과거로 UPDATE (kubernetes.md).
- 기존 Postgres 볼륨에는 초기화 스크립트가 자동으로 안 돈다 → 직접 실행 (web-chat.md, batch.md).
- 시각을 DB와 메시지에 함께 쓰면 **마이크로초로 자른다** (Windows Clock 100ns vs PostgreSQL µs).
- Spring Batch 버전을 올리면 batch 스키마 migration SQL을 새 버전으로 추가 (batch.md).
- 고정 날짜로 Redis 적재하는 테스트는 키 만료(종료 + 7일)가 지나면 깨진다 — 현재 시각 기준으로.

### 코드 함정
- Lua 스크립트는 기동 시 문자열로 읽어 `DefaultRedisScript(String, Class)` — ResourceScriptSource는 호출마다 파일 확인으로 모든 요청 직렬화 (coupon-issue.md).
- 메인 CommonErrorHandler Bean은 하나만 — 다른 컨테이너용 핸들러는 팩토리 안에서 생성 (coupon-issue.md, llm.md).
- JwtAuthenticationFilter는 @Component로 등록하지 않는다(두 번 실행). 구글 scope에 openid를 넣지 않는다 (auth.md).
- STOMP preserveReceiveOrder: 인터셉터 예외를 Spring이 삼킨다 → ERROR 프레임을 직접 보내고 null 반환. 세션 여럿인 회원에게 broadcast 전송은 실패 (web-chat.md).
- RedisMessageListenerContainer 기본 실행기는 메시지마다 새 스레드(순서 뒤섞임) → 단일 스레드. Executor를 Bean으로 등록하지 않는다 (web-chat.md).
- Hikari connection-timeout은 ms 숫자("3s"는 기동 실패).
- JDK HttpClient(RestClient JdkClientHttpRequestFactory)는 HTTP/1.1로 고정 — 기본 HTTP/2가 평문 http에서 h2c 업그레이드를 시도해 본문 있는 POST가 끊긴다(RST_STREAM) (llm-features.md).
- @SpringBatchTest는 테스트 클래스의 "StepExecution을 돌려주는 메서드"를 호출한다 — 그런 도우미 금지 (batch.md).
- @SpringBootTest는 지표 내보내기를 끈다 → @AutoConfigureObservability(tracing = false). 공유 registry의 Timer.max로 검증하지 말 것 (monitoring.md).
- 프론트: Vite 프록시는 적은 순서대로 처음 맞는 규칙 → 좁은 경로(/api/web-chat/rooms)를 /api보다 먼저. vitest 4는 mockReset: true 필요 (frontend.md).
