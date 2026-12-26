# Coupon Rush

대량 동시 요청에서도 정확히 선착순으로 발급되는 쿠폰/티켓팅 서비스입니다.
Redis(원자적 재고 차감), Kafka(비동기 발급), 소셜 로그인(카카오·네이버·구글) + JWT, React 화면을 단계적으로 적용한 학습 프로젝트입니다.

| 영역 | 기술 |
|---|---|
| Backend | Spring Boot 3.5, Java 21, Gradle, JPA, Flyway, Spring Security OAuth2 Client + JWT |
| Data | PostgreSQL 17 (pgvector), Redis 7.4, Kafka 3.9 (KRaft 단일 노드) |
| Frontend | React 19 + Vite 6 + TypeScript, React Router 7, TanStack Query 5, axios |
| Infra | Docker Compose (로컬) |

설계와 측정 결과는 [`docs/concurrency-notes.md`](docs/concurrency-notes.md)에, 진행 상황은 [`docs/progress.md`](docs/progress.md), 기능별 설계 메모는 [`docs/design/`](docs/design/), 규칙·명령은 [`CLAUDE.md`](CLAUDE.md)에 있습니다.

```
브라우저 ─ localhost:5173 (Vite) ─ 프록시 /api, /oauth2, /login/oauth2 ─▶ localhost:8080 (Spring Boot)
                                                                          ├─ PostgreSQL :5432
                                                                          ├─ Redis      :6379
                                                                          └─ Kafka      :9092
                                                                               │ llm-requests / llm-results
                                                                   llm-service :8081 (LLM 호출 전담, 공개 API 없음)
```

## 준비물

| 도구 | 버전 | 용도 |
|---|---|---|
| Docker Desktop | 최신 | Postgres / Redis / Kafka 컨테이너, 백엔드 테스트(Testcontainers) |
| Java (JDK) | 21 | 백엔드. Gradle은 `gradlew`가 내려받으므로 따로 설치하지 않음 |
| Node.js | 20 이상 | 프론트엔드 |
| Python + uv | 3.12 / 최신 | (선택) 임베딩 서비스 `embedding-service`. uv 설치: `python -m pip install --user uv` (실행은 `python -m uv …`) |

## 로컬 실행

아래 명령은 Windows PowerShell 기준입니다. macOS/Linux는 `.\gradlew`를 `./gradlew`로, `Copy-Item`을 `cp`로 바꾸면 됩니다.
**세 개의 터미널**에서 1 → 2 → 3 순서로 실행합니다.

### 0. 환경변수 파일 만들기 (처음 한 번)

```powershell
Copy-Item infra\.env.example infra\.env
```

`infra/.env`를 열어 **필수** 항목을 채웁니다 (아래 [환경변수](#환경변수) 참고). docker compose와 Spring Boot가 이 한 파일을 함께 읽습니다.
`.env`는 `.gitignore` 대상이라 커밋되지 않습니다.

### 1. 인프라: docker compose

```powershell
cd infra
docker compose up -d
docker compose ps        # postgres, redis, kafka 가 running(healthy) 인지 확인
```

| 컨테이너 | 포트 |
|---|---|
| coupon-rush-postgres | 5432 |
| coupon-rush-redis | 6379 |
| coupon-rush-kafka | 9092 (호스트용), 29092 (컨테이너끼리, 호스트에 열지 않음) |
| coupon-rush-llm-service | 없음 — `--profile llm` 일 때만 (아래 2-1) |

데이터는 Docker 볼륨에 남습니다. 끄기는 `docker compose down`, 데이터까지 지우려면 `docker compose down -v`입니다.

### 2. 백엔드: Spring Boot (8080)

```powershell
cd backend
.\gradlew :coupon-api:bootRun
```

- `backend/`는 Gradle 멀티모듈 루트입니다. `:coupon-api:bootRun`은 `backend/coupon-api` 폴더에서 실행되어 `../../infra/.env`를 읽습니다. **명령은 `backend/` 폴더에서** 입력합니다.
- 처음 기동할 때 Flyway가 스키마를 만들고, Kafka 토픽(`coupon-issue-requests`, `.DLT`)이 자동으로 생깁니다.
- 확인: `curl.exe http://localhost:9080/actuator/health` → `{"status":"UP",...}` (관리 포트 — 아래 표)
- 지표: `curl.exe http://localhost:9080/actuator/prometheus` → Prometheus 형식 지표 (10단계 모니터링이 읽는다)

**포트 두 개 (10-1)**: 앱마다 서비스 포트와 관리 포트를 따로 엽니다. 지표·상세 상태는 관리 포트에만 있고, 게이트웨이·Kubernetes Service는 서비스 포트만 연결하므로 밖에서 닿지 않습니다.

| 앱 | 서비스 포트 (요청 + Kubernetes probe `/livez`·`/readyz`) | 관리 포트 (`/actuator/health`·`/actuator/prometheus`) |
|---|---|---|
| coupon-api | 8080 | 9080 |
| llm-service | 8081 | 9081 |
| mcp-server | 8082 (127.0.0.1) | 9082 (127.0.0.1) |
| web-chat-service | 8083 | 9083 |

관리 포트 번호는 환경변수 `MANAGEMENT_SERVER_PORT`로 바꿀 수 있습니다(Spring 기본 이름이라 `.env.example`에는 없음). coupon-batch는 실행하고 끝나는 프로세스라 관리 포트가 없습니다.

### 2-1. (선택) LLM 서비스: llm-service (8081)

관리자 **이벤트 문구 생성**·챗봇을 쓸 때만 띄웁니다. 없어도 다른 기능은 모두 동작하고, 문구 생성·챗봇 질문만 60초 뒤 실패(TIMEOUT)합니다
(자연어 검색은 15초 뒤 키워드 검색으로 대신합니다).
기본은 **fake 제공자**(API 키·비용 없음, 입력으로 정해진 문구 3개)입니다. 실제 Claude를 쓰려면 `infra/.env`에
`LLM_PROVIDER=anthropic`과 `LLM_API_KEY=...`를 넣고 다시 띄웁니다 (호출마다 비용이 듭니다).

**fake와 실제(anthropic)의 차이** — fake는 LLM을 부르지 않고 **미리 만들어 둔 코드 규칙**으로 결과를 만듭니다.
요청 → Kafka → 캐시·예산 → 결과 발행까지의 흐름은 똑같이 실제로 동작하고, "결과를 누가 만드느냐"만 다릅니다.
그래서 fake 결과는 품질 확인용이 아니라 **흐름 확인용**입니다. fake가 아니면(anthropic + 키) Claude가 정상적으로 문장을 이해해 결과를 만듭니다.

| 기능 | fake (기본) — 결과를 만드는 코드 | anthropic — Claude 에게 주는 것 / 결과를 검사하는 코드 |
|---|---|---|
| 이벤트 문구 생성 | `FakeLlmClient.generateEventCopy` — 톤별 고정 문장에 키워드·수량·기간을 끼워 넣음 | `prompts/event-copy.v1.txt` + `EventCopyOutput` / `EventCopyOutputValidator` |
| 자연어 검색 | `FakeEventSearch` — 정해진 표현만 인식("진행 중", "남은", "이번 주 끝나는" 등), 나머지 단어 → keywords. 처음 보는 표현은 이해하지 못함 | `prompts/event-search.v1.txt` + `EventSearchOutput` / `EventSearchOutputValidator` |
| 챗봇 | `chatbot/model/FakeChatbotModel` — 정해진 말("내 쿠폰", "3번 이벤트", "발급해줘" …)로 도구를 하나 골라 mcp-server로 실제 조회하고, 결과를 틀에 넣어 답함. 앞 대화는 이해하지 못함 | `prompts/chatbot.v1.txt` + mcp-server 도구 목록 → Claude tool use (`client/anthropic/AnthropicChatbotModel`) |

(파일 위치: `backend/llm-service/src/main/java/com/couponrush/llmservice/client/`, 프롬프트는 `.../src/main/resources/prompts/`)
어느 제공자든 결과는 같은 계약 형식으로 나가므로 coupon-api는 차이를 모릅니다. 기동 로그의 `LLM 제공자: fake` / `anthropic`으로 어느 쪽인지 확인할 수 있습니다.

**챗봇을 쓰려면** mcp-server(8082)도 띄우고, `infra/.env`에 `MCP_SERVICE_TOKEN`·`INTERNAL_API_TOKEN`을 넣어야 합니다
(챗봇 → mcp-server → coupon-api 구간 인증. 없으면 챗봇 질문만 실패합니다). 지금은 **호스트 bootRun(B)에서만** 챗봇 도구가 동작합니다 —
mcp-server가 루프백(127.0.0.1)에서만 접속을 받아 컨테이너(A)에서는 닿지 않습니다.

두 가지 방법 중 **하나만** 씁니다 (둘 다 켜면 같은 컨슈머 그룹을 나눠 가져서 로그를 따라가기 어렵습니다).

**A. 컨테이너로 (compose `llm` 프로필)** — 코드를 고치지 않을 때

```powershell
cd infra
docker compose --profile llm up -d --build   # 처음엔 이미지 빌드로 몇 분. 이후 코드가 바뀌면 --build 를 다시
docker compose --profile llm ps              # coupon-rush-llm-service 가 running (healthy)
docker logs -f coupon-rush-llm-service       # "LLM 제공자: fake" 가 보이면 정상
```

- 기본 `docker compose up -d`에는 포함되지 않습니다(프로필). 끄기: `docker compose --profile llm stop llm-service`
- 컨테이너에는 `.env`를 통째로 넘기지 않고 `LLM_*`와 Kafka·Redis 주소만 넘깁니다 (JWT·OAuth·DB 비밀값은 받지 않음).
- 포트를 열지 않습니다 (공개 API 없음). 컨테이너 안에서는 Kafka에 `kafka:29092`로 접속합니다.

**B. 호스트에서 (bootRun)** — llm-service 코드를 고치며 볼 때

```powershell
cd backend
.\gradlew :llm-service:bootRun      # 다른 터미널에서. coupon-api 와 같은 infra/.env 를 읽음
```

- 공개 API가 없습니다. coupon-api와 Kafka(`llm-requests` → `llm-results`)로만 통신하고, 8081은 Kubernetes probe(`/livez`·`/readyz`)용입니다. 상태·지표는 관리 포트 9081(`/actuator/health`·`/actuator/prometheus`).

### 2-2. (선택) MCP 서버: mcp-server (8082)

AI 클라이언트(Claude Code 등)가 쿠폰 이벤트를 **조회 전용 도구**로 쓰게 해 주는 서버입니다. coupon-api(8080)의 공개 조회 API를 부릅니다.

```powershell
cd backend
.\gradlew :mcp-server:bootRun      # → http://localhost:8082/mcp (MCP Streamable HTTP)
```

| 도구 | 하는 일 |
|---|---|
| `search_events` | 자연어 질문으로 이벤트 검색 (coupon-api 자연어 검색, AI를 못 쓰면 키워드 검색 결과) |
| `get_event` | 이벤트 하나의 기간·상태·남은 수량 |
| `get_my_coupons` | **로그인한 본인**이 받은 쿠폰 (인자 없음 — 누구인지는 연결 인증으로만 정해짐) |

- 발급 도구는 없습니다. 결과의 `url`(이벤트 페이지)에서 사용자가 직접 발급합니다.
- 이 PC(127.0.0.1)에서만 접속됩니다. 허용한 Host 헤더(`localhost:8082`, `127.0.0.1:8082`)가 아니면 421로 거절합니다 (DNS 리바인딩 방지).

**인증** — 검색·상세는 인증 없이 됩니다. `get_my_coupons`는 로그인이 필요합니다.

| 누가 | 보내는 헤더 | mcp-server가 하는 일 |
|---|---|---|
| 사람 (Claude Code 등) | `Authorization: Bearer <coupon-api access token>` | 토큰을 coupon-api `GET /api/users/me/coupons`에 그대로 전달 (검증·만료 판정은 coupon-api) |
| 서버 (C2 챗봇, llm-service) | `X-Mcp-Service-Token` + `X-Mcp-User-Id` | 서비스 토큰 확인 → coupon-api 내부 API `GET /internal/users/{id}/coupons` (`X-Internal-Token`) |

Claude Code에서 내 쿠폰까지 쓰려면 access token(30분)을 연결 설정에 넣습니다.
1. 브라우저(5173)에서 로그인 → 개발자 도구(F12) **네트워크** 탭에서 `refresh` 요청의 응답 `accessToken` 값을 복사
2. `claude mcp add --transport http coupon-rush http://localhost:8082/mcp --header "Authorization: Bearer <복사한 값>"`
   (이미 추가했다면 `claude mcp remove coupon-rush` 후 다시 추가). 30분이 지나면 도구가 "로그인이 필요합니다"라고 알려 주니 같은 방법으로 바꿉니다.
- 서비스 인증은 `infra/.env`의 `MCP_SERVICE_TOKEN`, `INTERNAL_API_TOKEN`이 있을 때만 켜집니다 (없으면 그 경로만 꺼지고, 사람의 Bearer 경로는 그대로 동작).

### 2-3. (선택, 개발 중) 채팅 서버: web-chat-service (8083)

같은 이벤트 페이지를 보는 사람끼리 대화하는 WebSocket(STOMP) 서버입니다. Redis(`REDIS_HOST`·`REDIS_PORT`, coupon-api와 같은 값)와
자기 데이터베이스 `web_chat`(같은 Postgres 서버, 전용 계정 — `WEB_CHAT_DB_PASSWORD`)이 필요합니다. coupon-api의 `coupon_rush`는 쓰지 않습니다.

**처음 한 번: `web_chat` 데이터베이스 만들기.** `infra/.env`에 `WEB_CHAT_DB_PASSWORD`를 넣고 `docker compose up -d`를 다시 실행합니다.
빈 볼륨으로 처음 만드는 Postgres라면 초기화 스크립트(`infra/postgres/20-web-chat-db.sh`)가 자동으로 만들어 줍니다.
**지금까지 쓰던 볼륨이면 초기화 스크립트가 돌지 않으므로** 같은 스크립트를 직접 한 번 실행합니다 (여러 번 실행해도 됨):

```powershell
cd infra
docker compose up -d     # 새 환경변수·스크립트를 반영해 postgres 컨테이너를 다시 만든다 (데이터 볼륨은 그대로)
docker exec coupon-rush-postgres sh /docker-entrypoint-initdb.d/20-web-chat-db.sh   # → "web_chat 데이터베이스·계정 준비 완료"
```

테이블은 web-chat-service가 기동할 때 자기 Flyway로 만듭니다.

```powershell
cd backend
.\gradlew :web-chat-service:bootRun    # → ws://localhost:8083/ws/web-chat
```

- 방 = 이벤트: 구독 `/topic/events/{id}`, 보내기 `/app/events/{id}/chat` (`{"content": "..."}`, 500자), 내 메시지 거절 사유 `/user/queue/errors`.
- **보내려면 로그인 연결**: coupon-api `POST /api/web-chat/tickets`(로그인)로 1회용 티켓(30초)을 받아 STOMP CONNECT의 `ticket` 헤더에 넣습니다.
  티켓 없이 연결하면 읽기만 되고, 만료·재사용된 티켓은 연결이 거절됩니다. 다시 연결할 때마다 새 티켓을 받습니다. 화면(이벤트 상세의 채팅)은 이 과정을 알아서 합니다.
- 보낸 사람·닉네임은 서버가 티켓으로 정하고, 회원마다 10초에 5개까지 보낼 수 있습니다. 허용한 Origin(`http://localhost:5173`)의 브라우저만 연결됩니다.
- 보낸 메시지는 방에 먼저 전달된 뒤 모아서 저장됩니다(0.2초 간격). DB가 멈춰도 대화는 계속되고, 그동안의 메시지는 지난 대화에만 늦게 나타나거나(재시도) 빠집니다.
- 지난 대화: `GET http://localhost:8083/api/web-chat/rooms/{이벤트 ID}/messages` (공개) → 최근 50개(오래된 것부터) + `nextBeforeId`.
  더 이전은 `?beforeId={nextBeforeId}`, 개수는 `?size=1~100`.
- **여러 대로 띄울 수 있습니다**: 메시지는 Redis 채널 `web-chat:messages`로 모든 서버에 전달되어, 서로 다른 서버에 붙은 사람끼리 대화하고 순서도 같게 보입니다.
  로컬에서 두 대: 다른 창에서 `.\gradlew :web-chat-service:bootRun --args="--server.port=8084"`. Redis가 멈추면 보내기가 거절됩니다(`WEB_CHAT_UNAVAILABLE`, 연결은 유지).
  도배 제한도 Redis에서 세므로, 탭이 서로 다른 서버에 붙어도 회원 한 명의 한도는 그대로입니다.

### 2-4. (선택) 결과 집계 배치: coupon-batch (9단계)

끝난 이벤트의 결과(발급 수, 매진까지 걸린 시간, 분 단위 발급 추이, 실패 사유별 건수)를 통계 표 3개에 저장하는 Spring Batch입니다.
웹 서버가 아니라 **실행하면 Job 한 번 돌고 끝나는 프로그램**입니다. 배포에서는 매일 새벽 3시(KST)에 "어제 끝난 이벤트"를 집계합니다.

준비: `infra/.env`의 `COUPON_BATCH_DB_PASSWORD`와 계정 준비([환경변수](#환경변수) 표 참고), coupon-api를 한 번 띄워 Flyway V11·V12 적용.

```powershell
cd backend
.\gradlew :coupon-batch:bootRun                                  # 어제(KST) 끝난 이벤트
.\gradlew :coupon-batch:bootRun --args="--targetDate=2026-11-07" # 그 날짜
.\gradlew :coupon-batch:bootRun --args="--targetDate=2026-11-07 --rerun"   # 이미 성공한 날짜를 다시 집계
```

- 같은 날짜로 이미 성공했으면 실행하지 않고 끝납니다("이미 성공한 날짜라 실행하지 않음", 종료 코드 0). 다시 집계는 `--rerun` — 기존 결과를 지우고 새로 넣어 몇 번 돌려도 같은 결과입니다.
- 실패하면 종료 코드 1. 같은 날짜로 다시 실행하면 마지막으로 커밋한 이벤트 다음부터 이어서 합니다.
- `--targetDate`는 **어제까지만** 받습니다. 오늘·미래 날짜는 아직 안 끝난 이벤트가 진행 중 숫자로 저장돼 버려서 거절합니다(종료 코드 1).
- 결과: `coupon_stats`, `coupon_stats_minutes`, `coupon_stats_failures`. 실행 이력: `batch` 스키마의 `batch_job_execution` 등 (Spring Batch 표준 표).
- 접속 계정은 `coupon_batch` — 발급 표는 읽기만, 통계 표만 쓸 수 있습니다.
- 화면: 관리자로 로그인 → 끝난 이벤트 상세의 **[결과 통계 보기 (관리자)]** → `/admin/events/{id}/stats` (요약·시간대별 발급 그래프·실패 사유). 집계 전이면 안내만 나옵니다.

### 2-5. (선택) 모니터링: Prometheus + Grafana + 알림 (10단계)

bootRun으로 띄운 앱들의 지표(관리 포트 9080~9083, [2](#2-백엔드-spring-boot-8080)의 포트 표)를 모아 그래프로 봅니다. 볼 때만 켭니다.

```powershell
cd infra
docker compose --profile monitoring up -d     # 끄기: docker compose --profile monitoring stop
```

- 준비: `infra/.env`에 `GRAFANA_ADMIN_PASSWORD` ([환경변수](#환경변수) 표). 비어 있으면 Grafana 컨테이너가 뜨지 않습니다.
- **Grafana** http://localhost:3000 — 아이디 `admin`, 비밀번호는 위 값. 로그인하면 "Coupon Rush — 서비스 개요" 대시보드가 바로 열립니다(앱 UP/DOWN·요청 수·5xx·p95·힙·GC·DB 커넥션·Kafka lag). 패널 제목 옆 ⓘ에 설명이 있습니다.
  같은 폴더의 **"Coupon Rush — 업무 지표"**(10-3)는 앱 코드가 직접 세는 숫자입니다 — 발급 판정 결과(통과·소진·이미 받음…), Kafka 발행 실패,
  초당 접수 vs DB 반영, 접수 → DB 반영 시간(p50/p95/p99), 최종 결과(COMPLETED / FAILED 사유별), 컨슈머 재시도·DLT.
  지표 이름은 `coupon_issue_*`(Prometheus Query 에 `coupon_issue` 를 치면 자동완성). 회원·쿠폰 ID 는 지표에 넣지 않습니다 — 이벤트별 숫자는 9단계 결과 통계 화면.
  아래쪽 **LLM·검색** 구역(10-3b): 오늘 쓴 토큰 / 하루 예산, AI 조건으로 끝난 검색 비율, 검색이 어떻게 끝났나(AI 조건 / 키워드 대체 사유),
  접수 거절(한도·예산), 끝난 상태(TIMEOUT 등), llm-service 처리 결과(캐시 포함), 토큰(분당), 호출 시간 p95, 늦게 와서 버린 결과, 챗봇 도구 호출.
  지표 이름은 `llm_*`·`event_search_*`. llm-service 쪽 패널(토큰·예산·처리 결과·도구)은 **llm-service 를 bootRun 으로 띄웠을 때만** 값이 있습니다.
  fake 제공자의 토큰은 글자 수로 흉내 낸 값입니다.
  맨 아래 **채팅** 구역(10-3c): 지금 열린 연결(회원·비로그인), 초당 메시지(보냄 vs 방에 전달), 보내기 거절(도배 한도·내용·Redis 장애),
  연결 거절(티켓 만료 등), 대화 저장(성공·실패 시도·버림), 저장 대기열. 지표 이름은 `web_chat_*`, **web-chat-service 를 bootRun 으로 띄웠을 때만** 값이 있습니다.
  방(이벤트)별 숫자는 지표에 넣지 않습니다. 서버가 여러 대면 "방에 전달"이 "보냄 × 대수"가 정상입니다.
  그 아래 **의미 검색 — 임베딩** 구역(7단계 E5): embedding-service UP/DOWN, 검색에서 뜻 검색을 썼나(used·unavailable·skipped), 임베딩 요청(결과별),
  계산 시간 p95(검색어·쿠폰 글), 쿠폰 벡터 만들기, 메모리 vs 제한, 벡터로 바꾼 글 수. 지표 이름은 `embedding_*`(embedding-service)·`coupon_embedding_*`·`event_search_semantic_*`(coupon-api).
  embedding-service 쪽 패널은 **embedding 프로필 컨테이너를 켰을 때만** 값이 있습니다(`docker compose --profile embedding --profile monitoring up -d`).
- **Prometheus** http://localhost:9090 → Status → Targets 에서 앱마다 수집 성공(UP)/실패를 봅니다.
- **알림 (10-4)**: 규칙은 `infra/monitoring/prometheus/rules/coupon-rush.rules.yml`(19개 — 앱 다운, 가용 Pod 0개(클러스터 전용), 5xx 비율, 응답 느림, DB 커넥션 대기, 힙,
  Kafka 발행 실패, DLT, 재고 미적재, 컨슈머 밀림, LLM 예산 80%, LLM TIMEOUT 잦음, 임베딩 못 씀·토큰 거절·계산 실패·검색어 느림·메모리, 채팅 저장 포기·대기열).
  Prometheus http://localhost:9090/alerts 에서 규칙별 상태(inactive / pending = 조건은 맞지만 지속 시간 전 / firing),
  firing 은 **Alertmanager** http://localhost:9093 으로 넘어가 같은 앱·같은 문제끼리 묶입니다(Silences 로 잠시 끄기).
  지금은 보낼 곳 없이 화면에서만 봅니다(메신저로 받으려면 `infra/monitoring/alertmanager/alertmanager.yml`의 receivers — 웹훅 주소는 비밀값).
  로컬에서는 **bootRun 안 한 앱은 앱 다운 알림이 뜨는 게 정상**입니다(1분 뒤). mcp-server는 늘 DOWN이라 대상에서 뺐습니다(prometheus.yml 의 `down_expected: "true"` 표시).
  embedding-service(선택 프로필)도 같은 표시로 앱 다운에서 뺐습니다 — 켜 두었는데 검색이 임베딩을 못 쓰면 "임베딩 못 씀"(coupon-api 지표)이 뜹니다.
  규칙 테스트: `docker run --rm -v "C:/dev/coupon-rush/infra/monitoring/prometheus/rules:/rules:ro" --entrypoint promtool prom/prometheus:v3.16.0 test rules /rules/coupon-rush.rules.test.yml`
- 세 화면 모두 이 PC(127.0.0.1)에서만 열립니다.
- **mcp-server는 평소 DOWN이 정상**입니다(관리 포트가 127.0.0.1에만 열려 컨테이너에서 닿지 않음). 지표를 보려면 `.\gradlew :mcp-server:bootRun --args="--management.server.address=0.0.0.0"`.
  llm-service도 컨테이너(llm 프로필)로 띄우면 수집되지 않고, bootRun일 때만 됩니다.
- 대시보드는 `infra/monitoring/grafana/dashboards/*.json` 파일이 기준입니다. 화면에서 고쳤다면 대시보드 Export → JSON을 그 파일에 옮겨 커밋하세요(30초 안에 다시 읽음).
- 수집 대상·주기·알림 규칙을 바꾸면 파일 수정 후 `curl.exe -X POST http://localhost:9090/-/reload`(Alertmanager 설정은 `curl.exe -X POST http://localhost:9093/-/reload`).

### 3. 프론트엔드: Vite (5173)

```powershell
cd frontend
npm install              # 처음 한 번, package.json 이 바뀌었을 때
npm run dev
```

http://localhost:5173 에 접속합니다. 프론트엔드에는 환경변수가 없습니다. API 요청은 Vite 프록시가 8080으로 넘기므로 백엔드가 먼저 떠 있어야 합니다.
이벤트 상세 화면의 채팅은 채팅 서버(8083, [2-3](#2-3-선택-개발-중-채팅-서버-web-chat-service-8083))로 넘깁니다(`/ws/web-chat`, `/api/web-chat/rooms`).
채팅 서버를 띄우지 않으면 채팅 칸에 "다시 연결하는 중"만 보이고, 나머지 화면은 그대로 동작합니다.

### 4. (선택) 관리자 계정으로 이벤트 만들기

1. 화면에서 소셜 로그인을 한 번 합니다.
2. 내 계정을 관리자로 바꿉니다.
   ```powershell
   docker exec -it coupon-rush-postgres psql -U <POSTGRES_USER> -d <POSTGRES_DB> -c "select id, provider, nickname, role from users;"
   docker exec -it coupon-rush-postgres psql -U <POSTGRES_USER> -d <POSTGRES_DB> -c "UPDATE users SET role='ADMIN' WHERE id=<내 id>;"
   ```
3. 브라우저를 새로고침합니다. 새 토큰을 받을 때 권한을 DB에서 다시 읽습니다. 헤더에 **이벤트 만들기** 메뉴가 생기면 성공입니다.
4. 폼으로 이벤트를 만들면 생성 직후 화면에 **Redis 재고 적재 여부**가 표시됩니다. 직접 확인하려면:
   ```powershell
   docker exec coupon-rush-redis redis-cli GET "event:{1}:stock"   # {1} = 이벤트 ID, 총 수량과 같아야 함
   ```

### 2-6. (선택, 개발 중) 임베딩 서비스: embedding-service (8085, Python)

글을 벡터(숫자 768개)로 바꾸는 Python 서비스입니다 (의미 검색 — "커피"로 "아메리카노 쿠폰" 찾기, 7단계 E).
모델 `jhgan/ko-sroberta-multitask`를 **ONNX Runtime으로 직접** 돌립니다(PyTorch 없음). 처음 실행할 때 모델 약 420MB를 Hugging Face 캐시
(`%USERPROFILE%\.cache\huggingface`)에 받습니다.

coupon-api는 이 서비스로 **쿠폰마다 벡터를 만들어 `coupon_embeddings` 표에 저장**하고(E2), 검색할 때 검색어도 벡터로 바꿔 뜻이 가까운 쿠폰을 함께 찾습니다(E3).
- 쿠폰을 만들면 커밋 직후 따로(가상 스레드) 계산 — 관리자 응답은 기다리지 않습니다.
- 1분마다 채우기: 벡터가 없거나 모델이 다른 쿠폰을 채웁니다 (기존 쿠폰, 서비스가 꺼져 있던 동안 만든 쿠폰, 모델 교체).
- coupon-api의 `.env`에 같은 `EMBEDDING_API_TOKEN`이 없으면 이 기능은 꺼집니다 (embedding-service 없이 지금처럼 개발 가능).
- 확인: `docker exec coupon-rush-postgres psql -U coupon -d coupon_rush -c "SELECT coupon_id, model, vector_dims(embedding) FROM coupon_embeddings"`

준비: `infra/.env`에 `EMBEDDING_API_TOKEN` (없으면 뜨지 않음). 값은 암호용 난수 — 아래 명령 출력(16진수 64자)을 그대로 넣습니다.
다른 토큰(`MCP_SERVICE_TOKEN`, `INTERNAL_API_TOKEN`)과 다른 값을 쓰세요.

```powershell
$b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); -join ($b | % { $_.ToString('x2') })
# 출력 예: 3f9a…(64자) → infra/.env 에  EMBEDDING_API_TOKEN=3f9a…
```

**컨테이너로 실행** (Python 설치 없이, 처음엔 이미지를 만드느라 몇 분):

```powershell
cd infra
docker compose --profile embedding up -d --build     # → 127.0.0.1:8085 (메모리 700~900MB)
docker compose stop embedding-service                # 이것만 끄기
docker compose --profile embedding down              # 전부 내리기 (프로필을 빼면 다음에 켤 때 network not found, 데이터는 볼륨에 남음)
```

**직접 실행** (코드를 고칠 때) — 같은 8085 포트라 컨테이너와 **둘 중 하나만** 켭니다:

```powershell
cd embedding-service
python -m uv run embedding-service          # 서비스 8085, 관리 9085. 모델을 다 읽으면 /readyz 200 (몇 초)
python -m uv run pytest                     # 테스트 전체 (실제 모델 포함)
python -m uv run pytest -m "not model"      # 실제 모델 없이 API 규칙만 (1초)
```

> 💡 시스템 Python이 없는 PC(`python`이 Microsoft Store 안내만 띄움)라도 `embedding-service\.venv`가 이미 있으면
> `.\.venv\Scripts\embedding-service.exe` 로 바로 실행됩니다 — `.venv`는 uv가 받아 둔 Python(`%APPDATA%\uv\python`)을 씁니다.
> 의존성을 바꿨거나 `.venv`가 없으면 Python 3.12를 설치하고 위 `uv run` 명령으로.

| 경로 | 설명 |
|---|---|
| `POST :8085/internal/embeddings` | `{"texts":["커피"],"kind":"query"}` → `{"model","dim":768,"vectors":[[…]]}`. 헤더 `X-Internal-Token` 필수. 글 1~32개, 각 1~1000자. `kind`는 `query`(검색어) \| `passage`(쿠폰 글) |
| `GET :8085/livez`, `/readyz` | 모델을 읽는 중이면 readyz 503 |
| `GET :9085/actuator/health`, `/actuator/prometheus` | 다른 앱과 같은 관리 경로 |

## 환경변수

모두 `infra/.env`에 둡니다. **선택** 항목은 줄을 아예 쓰지 않으면 기본값이 적용됩니다.

> ⚠ `KEY=`처럼 **빈 값으로 남기면 기본값이 아니라 빈 문자열**이 들어갑니다. 쓰지 않을 항목은 주석(`#`)으로 둡니다.
> 또 Spring이 이 파일을 `.properties` 형식으로 읽기 때문에, `KEY=value # 설명`처럼 **값 뒤에 주석을 붙이면 주석까지 값이 됩니다.**

### 필수

| 변수 | 사용처 | 설명 |
|---|---|---|
| `POSTGRES_DB` | compose, 백엔드 | DB 이름 (예: `coupon_rush`) |
| `POSTGRES_USER` | compose, 백엔드 | DB 계정 (예: `coupon`) |
| `POSTGRES_PASSWORD` | compose, 백엔드 | DB 비밀번호. 컨테이너를 **처음 만들 때** 적용되며, 나중에 바꾸려면 볼륨을 지우고 다시 만들어야 합니다 |
| `WEB_CHAT_DB_PASSWORD` | compose, web-chat-service | 채팅 데이터베이스 `web_chat` 전용 계정 비밀번호 (D6). Postgres를 **처음 만들 때** 초기화 스크립트가 계정을 만들고, 기존 볼륨이면 [2-3](#2-3-선택-개발-중-채팅-서버-web-chat-service-8083)의 스크립트를 직접 실행. `POSTGRES_PASSWORD`와 다르게 |
| `COUPON_BATCH_DB_PASSWORD` | compose, coupon-batch | 배치 전용 계정 `coupon_batch` 비밀번호 (9단계, 계정 이름 고정). 표 권한은 coupon-api Flyway V12가 주고, 비밀번호는 Postgres를 **처음 만들 때** 초기화 스크립트가 넣는다. 기존 볼륨이면 `docker compose up -d` 후 `docker exec coupon-rush-postgres sh /docker-entrypoint-initdb.d/30-coupon-batch-db.sh` (여러 번 실행해도 되고, 실행할 때마다 비밀번호를 이 값으로 맞춤). **그다음 coupon-api를 다시 띄워야 접속된다** — 접속 권한(CONNECT)은 Flyway V12가 주므로 그 전에는 `permission denied for database`. 계정 이름은 밑줄 `coupon_batch`. 로컬 Kubernetes(기존 PVC)는 `local-setup.ps1` → `kubectl rollout restart statefulset/postgres -n coupon-rush`(Pod가 새 Secret·스크립트를 받게) → `kubectl exec -n coupon-rush postgres-0 -- sh /docker-entrypoint-initdb.d/30-coupon-batch-db.sh` |
| `JWT_SECRET` | 백엔드 | JWT 서명 키, 32바이트 이상 랜덤 문자열.<br>생성: `[Convert]::ToBase64String((1..48 \| % { Get-Random -Max 256 }))` |
| `KAKAO_CLIENT_ID` / `KAKAO_CLIENT_SECRET` | 백엔드 | 카카오 디벨로퍼스 > 앱 키 "REST API 키" / 보안 > Client Secret |
| `NAVER_CLIENT_ID` / `NAVER_CLIENT_SECRET` | 백엔드 | 네이버 개발자센터 > 내 애플리케이션 |
| `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` | 백엔드 | Google Cloud Console > 사용자 인증 정보 > OAuth 2.0 클라이언트 ID |

소셜 로그인 콘솔에는 Redirect URI로 `http://localhost:8080/login/oauth2/code/{kakao|naver|google}`을 등록합니다.
(쓰지 않는 제공자도 값은 있어야 기동됩니다. 임의 문자열을 넣어 두면 그 제공자 로그인만 실패합니다.)

### 선택

| 변수 | 기본값 | 설명 |
|---|---|---|
| `POSTGRES_HOST` | `localhost` | DB 호스트 |
| `POSTGRES_PORT` | `5432` | DB 포트. compose가 여는 호스트 포트도 이 값 |
| `WEB_CHAT_DB_USER` | `web_chat` | 채팅 데이터베이스 전용 계정 이름 (데이터베이스 이름은 `web_chat` 고정) |
| `REDIS_HOST` | `localhost` | Redis 호스트 (coupon-api·llm-service·web-chat-service가 같은 Redis) |
| `REDIS_PORT` | `6379` | Redis 포트. compose가 여는 호스트 포트도 이 값 |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka 브로커 주소 |
| `JWT_ACCESS_TOKEN_VALIDITY` | `30m` | access token 유효기간 |
| `JWT_REFRESH_TOKEN_VALIDITY` | `14d` | refresh token(HttpOnly 쿠키) 유효기간 |
| `AUTH_COOKIE_SECURE` | `false` | refresh 쿠키 Secure 속성. HTTPS 배포에서는 `true` |
| `FRONTEND_OAUTH2_REDIRECT_URI` | `http://localhost:5173/oauth/callback` | 로그인 성공/실패 후 백엔드가 돌려보낼 프론트 주소 |
| `COUPON_ISSUE_MODE` | `async` | `async`: Redis 판정 → Kafka → 202 + 결과 폴링 / `sync`: 바로 DB 저장 → 201 |
| `COUPON_ISSUE_STRATEGY` | `redis` | sync 모드의 재고 제어: `redis` \| `conditional-update` \| `pessimistic-lock` \| `optimistic-lock` |
| `COUPON_RECONCILE_ENABLED` | `true` | Redis ↔ DB 대조 점검 스케줄러 (10분, 불일치만 WARN 로그) |
| `KAFKA_TOPIC_PARTITIONS` | `3` | 발급 토픽 파티션 수 (늘리기만 가능) |
| `KAFKA_TOPIC_REPLICAS` | `1` | 토픽 복제 수 (로컬 단일 브로커는 1) |
| `KAFKA_CONSUMER_CONCURRENCY` | `3` | 서버 1대의 컨슈머 스레드 수 (파티션 수 이하) |
| `LLM_REQUEST_TIMEOUT` | `60s` | LLM 문구 생성 요청 마감. 이 안에 결과가 없으면 실패(TIMEOUT) |
| `LLM_RATE_LIMIT_PER_MINUTE` | `5` | 관리자 1명의 분당 LLM 요청 한도 (넘으면 429) |
| `LLM_RATE_LIMIT_PER_DAY` | `50` | 관리자 1명의 일일 LLM 요청 한도 (한국 자정 초기화) |
| `LLM_PROVIDER` | `fake` | llm-service의 LLM 제공자: `fake`(키·비용 없음) \| `anthropic`. `anthropic`이어도 `LLM_API_KEY`가 비면 fake로 동작 |
| `LLM_API_KEY` | (없음) | Anthropic API 키. **비밀값**, llm-service만 읽음 |
| `LLM_MODEL` | `claude-sonnet-5-5` | 모델 ID (예: `claude-haiku-5-5`, `claude-opus-5-5`) |
| `LLM_DAILY_TOKEN_BUDGET` | `50000` | 서비스 전체 하루 토큰(입력+출력) 예산, 한국 자정 초기화. 넘으면 문구 생성 요청을 접수 단계에서 429로 거절 |
| `MCP_SERVICE_TOKEN` | (없음 = 꺼짐) | 챗봇 서버(llm-service) → mcp-server 서비스 인증 값(`X-Mcp-Service-Token`). **비밀값**, mcp-server·llm-service가 같은 값을 읽음. 없으면 챗봇 질문이 실패(LLM_UNAVAILABLE). 사람이 Claude Code로 쓸 때는 필요 없음 |
| `MCP_SERVER_URL` | `http://localhost:8082/mcp` | 챗봇(llm-service)이 도구를 부르는 mcp-server 주소 |
| `INTERNAL_API_TOKEN` | (없음 = 꺼짐) | mcp-server → coupon-api 내부 API(`/internal/**`) 인증 값(`X-Internal-Token`). **비밀값**, coupon-api·mcp-server가 같은 값을 읽음. `MCP_SERVICE_TOKEN`과 다르게 |
| `EMBEDDING_API_TOKEN` | (없음 = 꺼짐) | coupon-api → embedding-service 인증 값(`X-Internal-Token`). **비밀값**, coupon-api·embedding-service가 같은 값을 읽음. embedding-service는 비어 있으면 뜨지 않고, coupon-api는 쿠폰 벡터 기능을 끔. 위 두 토큰과 다르게 |
| `EMBEDDING_SERVICE_URL` | `http://localhost:8085` | coupon-api가 부르는 embedding-service 주소 |
| `DUCKDNS_TOKEN` | (없음) | AWS 배포 때만. duckdns.org 로그인 화면의 token — `infra/k8s/aws-setup.ps1`이 `couponrush.duckdns.org`를 NLB IP로 갱신. **비밀값**, 앱·클러스터에는 넣지 않음 |
| `GRAFANA_ADMIN_PASSWORD` | (없음) | 모니터링(10단계) Grafana 관리자(`admin`) 비밀번호. `--profile monitoring`일 때만 쓰고, 비어 있으면 Grafana가 뜨지 않음(기본 admin/admin 방지). 처음 만들 때만 적용 — 바꾸려면 화면에서 바꾸거나 `grafana-data` 볼륨 삭제. **비밀값** |

`.env`는 기동할 때만 읽습니다. 값을 바꾸면 `bootRun`(포트·DB 값이면 `docker compose`도)을 다시 시작하세요.

## 테스트

```powershell
cd backend;  .\gradlew test        # 모든 모듈. Testcontainers 로 Postgres/Redis/Kafka 를 따로 띄움 (Docker 실행 필요, .env 불필요)
cd frontend; npm test              # Vitest + React Testing Library
cd embedding-service; python -m uv run pytest   # Python 임베딩 서비스 (처음엔 모델 약 420MB 다운로드)
cd frontend; npm run build         # 타입 검사 + 프로덕션 빌드
cd backend;  .\gradlew :coupon-api:benchmark   # (선택) 방식별 성능 측정, 약 12분 → coupon-api/build/benchmark/*.md
```

## 서비스 이미지 빌드 (8단계 Kubernetes용)

저장소 루트에서 실행합니다. 백엔드는 빌드 컨텍스트가 `backend/`(멀티모듈 루트)이고, 이미지 안에서 Gradle로 bootJar만 만듭니다(테스트는 위 명령으로 따로).

```powershell
foreach ($m in 'coupon-api','llm-service','mcp-server','web-chat-service','coupon-batch') {
  docker build -f "backend/$m/Dockerfile" -t "coupon-rush/${m}:local" backend
}
docker build -t coupon-rush/frontend:local frontend   # npm run build 결과를 담은 Nginx (8080, 비root)
docker build -t coupon-rush/embedding-service:local embedding-service   # Python + 모델 (1.35GB, 처음엔 모델 약 420MB 다운로드)
```

모든 이미지는 root가 아닌 사용자로 실행됩니다(백엔드 uid 10001, 프론트 nginx uid 101). Docker Desktop Kubernetes(kubeadm 방식)는 로컬 이미지를 그대로 씁니다(저장소에 push 불필요).

## 로컬 Kubernetes로 실행 (8단계, 배포 모양 확인용)

평소 개발은 위의 compose + bootRun + `npm run dev`가 빠릅니다. 이 방법은 "배포하면 이렇게 돈다"를 확인할 때 씁니다. 데이터(DB·Redis·Kafka)는 compose와 **따로**입니다.

준비: Docker Desktop → Settings → Kubernetes → Enable(**kubeadm** 방식 — kind 방식은 로컬 이미지를 못 씀), 위 "서비스 이미지 빌드"로 이미지 7개.
소셜 로그인을 하려면 각 제공자 콘솔에 `http://localhost/login/oauth2/code/{kakao|naver|google}`도 등록합니다(기존 8080 주소는 bootRun용으로 그대로).

```powershell
powershell -ExecutionPolicy Bypass -File infra/k8s/local-setup.ps1   # 네임스페이스 + Secret(infra/.env에서) + ConfigMap
kubectl apply -k infra/k8s/overlays/local                            # Postgres·Redis·Kafka + 앱 5개(임베딩 서비스 포함) + 게이트웨이 + 결과 집계 CronJob
kubectl get pods -n coupon-rush                                      # 11개 모두 Running(1/1)
```

브라우저: **http://localhost** (게이트웨이 Nginx가 화면 + /api 등을 각 서비스로 나눔).

- 이미지를 다시 빌드했으면(같은 `:local` 태그) `kubectl rollout restart deploy -n coupon-rush`
- `.env` 값을 바꿨으면 `local-setup.ps1`을 다시 실행한 뒤 같은 rollout restart
- 내리기: `kubectl delete -k infra/k8s/overlays/local` (데이터는 PVC에 남음). 데이터까지 지우기: `kubectl delete pvc -n coupon-rush --all`
- 관리자 만들기: `kubectl exec -it postgres-0 -n coupon-rush -- psql -U <POSTGRES_USER> -d <POSTGRES_DB>` 에서 `UPDATE users SET role='ADMIN' WHERE id=<내 id>;` 후 다시 로그인
- **결과 집계 배치(9단계)**: CronJob `coupon-batch`가 매일 03:00(KST)에 어제 끝난 이벤트를 집계합니다(클러스터가 꺼져 있던 날은 건너뜀).
  손으로 한 번: `kubectl create job --from=cronjob/coupon-batch coupon-batch-manual-1 -n coupon-rush` → `kubectl logs -n coupon-rush job/coupon-batch-manual-1`.
  **9단계 전부터 쓰던 클러스터(기존 PVC)**는 배치 계정이 없습니다 — `local-setup.ps1` → coupon-api 이미지 다시 빌드 + `kubectl rollout restart deploy/coupon-api`(V11·V12)
  → `kubectl rollout restart statefulset/postgres`(새 Secret·스크립트) → `kubectl exec -n coupon-rush postgres-0 -- sh /docker-entrypoint-initdb.d/30-coupon-batch-db.sh`

### 클러스터 모니터링 (10-5, kube-prometheus-stack Helm)

클러스터 앱(Pod)의 지표를 클러스터 안의 Prometheus·Grafana·Alertmanager 로 모읍니다. 대시보드·알림 규칙·Alertmanager 설정은 compose 와 **같은 파일**(`infra/monitoring/`)을 씁니다.
준비: Helm(`winget install Helm.Helm`), `infra/.env`의 `GRAFANA_ADMIN_PASSWORD`, 앱이 클러스터에 떠 있을 것(위). compose 모니터링은 꺼 둡니다(같은 포트·메모리).

```powershell
powershell -ExecutionPolicy Bypass -File infra/k8s/monitoring-setup.ps1   # Secret·대시보드·규칙 + helm upgrade --install + PodMonitor (다시 실행 = 갱신)
kubectl get pods -n monitoring                                           # operator·prometheus·alertmanager·grafana·kube-state-metrics
kubectl port-forward -n monitoring svc/monitoring-grafana 3000:80        # http://localhost:3000 (admin / GRAFANA_ADMIN_PASSWORD)
kubectl port-forward -n monitoring svc/monitoring-kube-prometheus-prometheus 9090      # http://localhost:9090 → Status → Targets
kubectl port-forward -n monitoring svc/monitoring-kube-prometheus-alertmanager 9093    # http://localhost:9093
```

- 화면은 게이트웨이(http://localhost)에 붙이지 않고 port-forward 로만 엽니다.
- Grafana 의 "Coupon Rush" 폴더에 우리 대시보드 2개, 그 밖의 폴더에 차트가 주는 Kubernetes 대시보드(Pod·네임스페이스별 CPU·메모리 등)가 있습니다.
- 대시보드 JSON·알림 규칙·alertmanager.yml 을 고쳤으면 `monitoring-setup.ps1` 을 다시 실행합니다.
- 지우기: `helm uninstall monitoring -n monitoring; kubectl delete -k infra/k8s/monitoring` (수집 데이터 PVC 는 남음 — `kubectl delete pvc -n monitoring --all`).
- AWS EKS 에서는 `-Target aws` (아래 AWS 절).

## AWS EKS로 실행 (8단계, 공부할 때만 켜고 지우기)

결정·구조·비용은 [docs/aws-deploy.md](docs/aws-deploy.md). **켜 둔 동안 시간당 약 $0.35~0.40** (시드니, 2026-11 추정).

준비(처음 한 번): AWS CLI·eksctl·Helm 설치(`winget install Amazon.AWSCLI`, `eksctl.eksctl`, `Helm.Helm`), `aws login --region ap-southeast-2`,
`infra/.env`에 `DUCKDNS_TOKEN`, 소셜 로그인 콘솔에 `https://couponrush.duckdns.org/login/oauth2/code/{kakao|naver|google}`. Docker Desktop 실행(이미지 빌드).

```powershell
eksctl create cluster -f infra/eks/cluster.yaml                       # 15~20분 — 여기서부터 요금
powershell -ExecutionPolicy Bypass -File infra/k8s/aws-setup.ps1      # ECR·이미지·컨트롤러·앱·DuckDNS·인증서 (이미지 그대로면 -SkipBuild)
# … https://couponrush.duckdns.org 에서 확인 …
powershell -ExecutionPolicy Bypass -File infra/k8s/monitoring-setup.ps1 -Target aws   # (선택, 10-5b) 모니터링 + node-exporter, 디스크 gp3 5Gi. 화면은 위 port-forward 그대로
powershell -ExecutionPolicy Bypass -File infra/k8s/aws-teardown.ps1   # 인증서 백업 → NLB·EBS(모니터링 디스크 포함) 먼저 삭제 → 클러스터 삭제 → 남은 것 확인
```

- **클러스터를 `eksctl delete cluster`로 바로 지우지 말 것** — NLB·EBS 디스크가 AWS에 남아 요금이 계속 나간다. 항상 aws-teardown.ps1로.
- 인증서는 처음엔 staging(브라우저 경고). 발급이 되면 `infra/k8s/aws/cert-manager/certificate.yaml`을 `letsencrypt-prod`로 바꾸고 setup을 다시 실행.
- 인증서 백업은 `%USERPROFILE%\.coupon-rush\gateway-tls.json`(개인 키 포함, 저장소 밖). 다음 클러스터에서 되돌려 Let's Encrypt 발급 한도(주 5회)를 아낀다.

### DBeaver 등 DB 도구로 클러스터 DB 보기

클러스터 Postgres는 PC에 포트가 열려 있지 않습니다(브라우저는 게이트웨이 → 앱 → DB로만 닿음). DB 도구로 보려면 **먼저 port-forward로 통로를 엽니다**.

```powershell
kubectl port-forward -n coupon-rush pod/postgres-0 15432:5432   # "Forwarding from 127.0.0.1:15432" — 이 터미널은 켜 둔다
```

DBeaver 새 연결(PostgreSQL): Host `localhost`, Port **`15432`**, Database·Username·Password는 `infra/.env`의 `POSTGRES_DB`·`POSTGRES_USER`·`POSTGRES_PASSWORD`
(채팅 DB는 Database `web_chat` + `WEB_CHAT_DB_USER`·`WEB_CHAT_DB_PASSWORD`, 또는 PostgreSQL 탭 "Show all databases").

- 터미널을 닫거나 Pod가 다시 뜨면 끊긴다 → 명령을 다시 실행
- 5432가 아니라 15432인 이유: compose Postgres(localhost:5432)와 겹치지 않게. **두 DB는 데이터가 다르다** — 연결 이름을 "coupon-rush (k8s)"처럼 구분할 것
- 통로는 PC 안(127.0.0.1)에서만 열린다. 쿠폰·발급 데이터를 직접 고치면 Redis와 어긋날 수 있어 조회 위주로

## 문제 해결

| 증상 | 원인 / 해결 |
|---|---|
| bootRun이 `Could not resolve placeholder 'POSTGRES_DB'` | `infra/.env`가 없음, 또는 `:coupon-api:bootRun`이 아닌 다른 작업 폴더에서 실행함 (`.env`를 `backend/coupon-api` 기준 `../../infra/.env`로 찾음) |
| `docker compose up`이 `POSTGRES_PASSWORD 를 설정하세요` (또는 `WEB_CHAT_DB_PASSWORD`·`COUPON_BATCH_DB_PASSWORD`) | `infra/.env`의 필수 값이 비어 있음 |
| web-chat-service 기동이 `database "web_chat" does not exist` 또는 `password authentication failed for user "web_chat"` | 기존 볼륨이라 초기화 스크립트가 안 돎 → [2-3](#2-3-선택-개발-중-채팅-서버-web-chat-service-8083)의 `20-web-chat-db.sh` 직접 실행. 비밀번호를 나중에 바꿨다면 스크립트는 기존 계정 비밀번호를 바꾸지 않으므로 `ALTER ROLE web_chat PASSWORD '...'` |
| DB 접속이 `password authentication failed` | 볼륨이 예전 비밀번호로 만들어짐. 로컬 데이터라면 `docker compose down -v` 후 다시 `up` |
| 화면 API가 전부 실패, Vite 터미널에 `http proxy error ... ECONNREFUSED` | 백엔드(8080)가 떠 있지 않음 |
| 로그인 시 "등록되지 않은 redirect_uri" | 제공자 콘솔에 `http://localhost:8080/login/oauth2/code/{provider}` 미등록 (로컬 Kubernetes로 띄웠으면 `http://localhost/login/oauth2/code/{provider}`) |
| 발급 시 503 "준비 중" | 해당 이벤트의 Redis 재고가 없음 → `POST /api/admin/coupons/{id}/stock/sync` (관리자 토큰) |
| PowerShell의 `curl`이 이상하게 동작 | PowerShell 5.1의 `curl`은 `Invoke-WebRequest` 별칭입니다. `curl.exe`를 사용하세요 |

## 폴더 구조

```
backend/   Gradle 멀티모듈 루트
  coupon-api/   Spring Boot (com.couponrush.{auth, user, coupon, llm, search, chatbot, global}), Flyway 마이그레이션, Lua 스크립트
  llm-service/  LLM 호출 전담 Spring Boot (Kafka 컨슈머, DB 없음)
  mcp-server/   AI 클라이언트용 MCP 도구 서버 (coupon-api 조회 API 어댑터, DB 없음)
  web-chat-service/ 이벤트별 실시간 채팅방 (WebSocket + STOMP, 자기 DB web_chat — 대화 저장)
  coupon-batch/ 끝난 이벤트 결과 집계 Spring Batch (실행하고 끝나는 프로세스, 전용 계정 coupon_batch, 실행 이력은 batch 스키마)
  libs/llm-contract/  두 서비스가 주고받는 Kafka 메시지 계약
  libs/web-chat-contract/  coupon-api ↔ web-chat-service 채팅 연결 티켓 계약 (Redis 키·값 모양)
frontend/  React (src/{api, hooks, components, pages, auth, utils}), Dockerfile + nginx/ (이미지용 Nginx 설정)
embedding-service/  Python(uv) 임베딩 서비스 — 글 → 벡터 (ko-sroberta, ONNX Runtime, DB 없음)
infra/     docker-compose.yml, .env.example, postgres/ (초기화 스크립트: pgvector, web_chat 데이터베이스, coupon_batch 계정),
           monitoring/ (Prometheus 수집 설정, Grafana 데이터 소스·대시보드 JSON — 10단계)
docs/      동시성·Redis·Kafka 설계와 측정 기록
```
