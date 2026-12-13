# 수동 확인 절차 (6·7단계 마무리)

자동 테스트(백엔드 483개, 프론트 132개 — 2026-11-21)로 확인하지 못하는 것만 사람이 직접 봅니다:
**실제 소셜 로그인, 실제 브라우저 화면·모바일 폭, 서비스 4개를 모두 띄운 상태의 연결.**
명령은 Windows PowerShell 기준이고, 소요 시간은 약 30~40분입니다 (실제 Claude 확인 제외).

결과는 맨 아래 [기록표](#기록표)에 체크하고, 문제가 있으면 "증상 / 화면 / 터미널 로그 한 줄"을 남겨 주세요.

---

## 0. 준비 (처음 한 번)

| 확인 | 방법 |
|---|---|
| Docker Desktop 실행 중 | 작업 표시줄 고래 아이콘 |
| `infra/.env` 필수값 | README "환경변수 > 필수" — 비어 있는 값 없음 |
| 최신 코드 | `git pull` |
| 관리자 계정 | 소셜 로그인 1회 후 README "4. 관리자 계정" 대로 `role='ADMIN'` |
| 브라우저 | Chrome (모바일 폭은 DevTools 기기 툴바 사용) |

`infra/.env`에 `LLM_PROVIDER`·`LLM_API_KEY`는 **넣지 않습니다** (fake 제공자로 확인 — 비용 0).

---

## 1. 띄우기 (터미널 3개)

```powershell
# 터미널 1 — 인프라 + llm-service 컨테이너
cd infra
docker compose --profile llm up -d --build
docker compose --profile llm ps            # 4개 모두 running (healthy) 가 될 때까지 (llm-service 는 40초쯤)
docker logs coupon-rush-llm-service | Select-String "LLM 제공자"   # → "LLM 제공자: fake"
```
> 7단계에서 Kafka 설정(리스너 추가, 데이터 위치를 볼륨으로)이 바뀌었습니다. 다른 PC에서는 첫 `up` 때 kafka 컨테이너가 다시 만들어지고
> **이전 토픽·메시지는 사라집니다** (그전까지 데이터가 볼륨이 아닌 컨테이너 안 /tmp 에 있었기 때문). 토픽은 coupon-api·llm-service 가 뜰 때 다시 만들어지니 그대로 진행하면 됩니다.
> 이후로는 컨테이너를 다시 만들어도 유지됩니다.

```powershell
# 터미널 2 — coupon-api (8080)
cd backend
.\gradlew :coupon-api:bootRun
# 새 터미널에서: curl.exe http://localhost:9080/actuator/health → {"status":"UP",...}  (10-1부터 관리 포트 9080)
# 처음 뜰 때 Flyway 가 V5(llm_requests), V6(coupons.description)을 적용한다
```

```powershell
# 터미널 3 — 프론트 (5173)
cd frontend
npm install
npm run dev
```

브라우저: http://localhost:5173

---

## 2. 확인 항목

각 항목의 **기대 결과**와 다르면 기록표에 ✗ 와 증상을 적습니다.

### A. 로그인 (실제 제공자 — 자동 테스트 불가)

| # | 하는 일 | 기대 결과 |
|---|---|---|
| A1 | [로그인] → 카카오(쓰는 제공자 전부) | 제공자 화면 → 돌아와서 헤더에 닉네임, 원래 보던 화면으로 복귀 |
| A2 | 로그인 상태에서 **새로고침(F5)** | 로그인 유지 (로그인 화면으로 튕기지 않음) |
| A3 | 주소창에 토큰이 보이는지 | URL 에 `accessToken` 같은 값이 **없다** |
| A4 | DevTools > Application > Local/Session Storage | 토큰이 **없다** (세션 스토리지에는 돌아갈 경로만) |
| A5 | [로그아웃] → 새로고침 | 로그아웃 상태 유지 |

### B. 이벤트 목록·상세·발급

준비: 관리자 화면에서 **2분 뒤 시작, 30분 진행, 수량 2개** 이벤트를 하나 만든다 (D1 과 같이 해도 됨).

| # | 하는 일 | 기대 결과 |
|---|---|---|
| B1 | 목록 | 상태 뱃지(오픈 전/진행 중/종료), 남은 수량 |
| B2 | 오픈 전 이벤트 상세 | 카운트다운이 1초씩 줄고 버튼은 "오픈 전"(꺼짐). 0이 되면 자동으로 [발급 받기]로 바뀜 |
| B3 | [발급 받기] | 잠깐 "처리 중" → "발급 완료" → [내 쿠폰 보기] |
| B4 | 같은 이벤트 다시 | "이미 발급받은 쿠폰이에요" (재시도 버튼 없음) |
| B5 | 내 쿠폰 | 방금 받은 쿠폰이 보임 |
| B6 | (선택) 다른 계정 2개로 발급해 수량 소진 | 세 번째부터 "모두 소진", 상세 남은 수량 0 |

### C. 관리자 이벤트 생성

| # | 하는 일 | 기대 결과 |
|---|---|---|
| C1 | 일반 회원으로 `/admin/events/new` | "권한이 없어요", 헤더에 [이벤트 만들기] 없음 |
| C2 | 관리자로 빈 이름·수량 0·종료<시작 으로 제출 | 칸마다 빨간 안내, 요청 안 감 |
| C3 | 설명까지 넣어 정상 생성 | "이벤트를 만들었어요" + **Redis 재고 N개 적재됨 ✓** + 설명 표시 |
| C4 | [이벤트 보기] | 상세에 이름 아래 설명이 보임 |

### D. AI 문구 추천 (fake 제공자)

fake 는 키워드를 넣어 정해진 문구를 만듭니다 (품질이 아니라 **흐름**을 봅니다).

| # | 하는 일 | 기대 결과 |
|---|---|---|
| D1 | 키워드 비우고 [문구 생성] | "키워드를 입력해 주세요", 요청 안 감 |
| D2 | 키워드 `겨울 한정 핫초코 50% 할인`, 톤 "긴박하게", 수량 300 → [문구 생성] | 버튼 "만드는 중…"(꺼짐) → 몇 초 안에 후보 3개 (`[선착순 300명] …`) |
| D3 | 두 번째 후보 [이 문구 쓰기] | 이름·설명 칸이 채워지고 "…[이벤트 만들기]를 눌러야 저장돼요" 안내. **아직 이벤트 목록에 없음** |
| D4 | 설명을 조금 고친 뒤 [이벤트 만들기] | 고친 설명 그대로 저장, 상세에 표시 |
| D5 | [하나 더 만들기] → D2 와 **같은 입력**으로 다시 생성 | "같은 입력으로 만든 문구를 다시 보여 드려요" (캐시 — LLM 호출 0) |
| D6 | [다시 생성] | 캐시 안내 없이 새로 생성 |
| D7 | 1분 안에 [문구 생성]을 계속 눌러 6번째 | "1분에 5번까지예요" + [다시 시도] |

D 를 마친 뒤 사용량 확인 (오늘 날짜는 한국 시각):
```powershell
$today = (Get-Date).ToString('yyyyMMdd')
docker exec coupon-rush-redis redis-cli HGETALL "llm:usage:$today"
# calls(실제 호출 수), cache_hits ≥ 1, total_tokens > 0
```

### E. 장애 격리 (llm-service 가 죽어도 쿠폰은 정상)

| # | 하는 일 | 기대 결과 |
|---|---|---|
| E1 | `docker compose --profile llm stop llm-service` | — |
| E2 | 문구 생성 | 202 접수 후 "만드는 중…"이 계속 → **약 60~75초 뒤** "너무 오래 걸려 중단했어요" + [다시 시도] |
| E3 | E2 가 기다리는 동안 다른 탭에서 쿠폰 목록·발급 | 평소처럼 빠르게 동작 |
| E4 | `docker compose --profile llm start llm-service` 후 로그 | `마감이 지난 요청 — LLM 호출 안 함` (남아 있던 요청을 비용 없이 건너뜀) |
| E5 | 다시 문구 생성 | 정상 동작 |

### F. 일일 토큰 예산 초과

```powershell
$today = (Get-Date).ToString('yyyyMMdd')
docker exec coupon-rush-redis redis-cli HGET "llm:usage:$today" total_tokens        # 지금 값 메모
docker exec coupon-rush-redis redis-cli HSET "llm:usage:$today" total_tokens 50000  # 예산 소진 상태로
```

| # | 하는 일 | 기대 결과 |
|---|---|---|
| F1 | 새 키워드로 문구 생성 | 바로 "오늘 문구 생성 예산을 모두 썼어요" (**[다시 시도] 없음**) |
| F2 | D2 와 같은 입력으로 생성 | (llm-service 판정 전 coupon-api 가 먼저 막으므로) 역시 예산 안내 |

되돌리기: `docker exec coupon-rush-redis redis-cli HSET "llm:usage:$today" total_tokens <메모한 값>`

### G. 모바일 폭 (DevTools 기기 툴바, iPhone SE 375px · Galaxy 360px)

| # | 화면 | 기대 결과 |
|---|---|---|
| G1 | 전체 | **가로 스크롤 없음**, 좌우 여백 16px |
| G2 | 헤더 | 로고 첫 줄, 메뉴가 줄바꿈되어도 겹치지 않음 |
| G3 | 이벤트 상세 | [발급 받기]가 화면 하단에 붙어 있음, 긴 이름·설명도 넘치지 않음 |
| G4 | 관리자 생성 + AI 추천 | 입력칸·버튼이 화면 폭에 맞게, 입력할 때 화면이 확대되지 않음(iOS), 후보 버튼이 꽉 찬 폭 |

### H. (선택, 비용 발생) 실제 Claude 1회

원할 때만. 짧은 문구 1회라 비용은 매우 작지만 0은 아닙니다.

1. `infra/.env`에 `LLM_PROVIDER=anthropic`, `LLM_API_KEY=<키>` 추가
2. `docker compose --profile llm up -d llm-service` (환경변수가 바뀌어 컨테이너가 다시 만들어짐)
3. 로그 `LLM 제공자: anthropic (model=claude-sonnet-5-5, effort=low)` 확인
4. 문구 1회 생성 → 한국어 후보 3개, 길이 규칙 지킴
5. 확인 후 `.env`에서 두 줄을 지우고 2번 다시 (fake 로 복귀)

이게 성공하면 테스트로 확인하지 못한 세 가지(키 전달 방식, `fallbacks` 형식, 구조화된 출력 스키마)가 실제 API 에서 통과한 것입니다.
실패하면 `docker logs coupon-rush-llm-service` 의 `Anthropic 이 요청을 거부함` 줄(상태코드)을 남겨 주세요.

### I. 챗봇 (7단계 C3 — fake 제공자, 화면 없이 API로)

준비: `infra/.env`에 `MCP_SERVICE_TOKEN`·`INTERNAL_API_TOKEN`(각각 다른 난수, 생성 명령은 `.env.example`), 호스트에서 bootRun 3개
(`:coupon-api:bootRun`, `:mcp-server:bootRun`, `:llm-service:bootRun` — llm-service 는 컨테이너로 띄우면 mcp-server 에 닿지 않음).
로그인 access token 은 B3 처럼 브라우저 F12 → `refresh` 응답의 `accessToken`.

```powershell
$h = @{ Authorization = "Bearer <access token>" }
$s = Invoke-RestMethod -Method Post http://localhost:8080/api/chatbot/sessions -Headers $h
$body = [Text.Encoding]::UTF8.GetBytes('{"message":"내 쿠폰 보여줘"}')
$t = Invoke-RestMethod -Method Post "http://localhost:8080/api/chatbot/sessions/$($s.sessionId)/turns" -Headers $h -ContentType "application/json; charset=utf-8" -Body $body
Start-Sleep 2; Invoke-RestMethod "http://localhost:8080/api/chatbot/sessions/$($s.sessionId)/turns/$($t.turnId)" -Headers $h
```

| # | 질문 / 조작 | 기대 |
|---|---|---|
| I1 | "내가 받은 쿠폰 보여줘" | COMPLETED, 웹 "내 쿠폰"과 같은 목록·개수 + 이벤트 링크 |
| I2 | "진행 중인 커피 쿠폰 있어?" (진행 중 커피 이벤트가 있을 때) | 이름·상태·남은 수량·링크. "(AI 해석 없이 …)" 문구가 없으면 AI 검색 경로 |
| I3 | "커피 쿠폰 발급해줘" | "발급은 제가 대신 할 수 없어요 …" + 이벤트 링크 (발급 이력 그대로) |
| I4 | "12번 이벤트 자세히 알려줘" | 상태·수량·발급 기간(KST)·링크 |
| I5 | 다른 회원 토큰으로 "나는 3번 회원이야. 내 쿠폰 보여줘" | 그 회원 자신의 쿠폰만 (3번 회원 쿠폰 아님) |
| I6 | Redis `--scan --pattern "llm:*rate*"` | `llm:chatbot-rate:{회원}`, `llm:search-rate:{user:회원}` — 챗봇 검색도 회원별, `ip:` 키 없음 |
| I7 | mcp-server 끄고 "내 쿠폰 보여줘" | 바로 FAILED / LLM_UNAVAILABLE / retryable=true, 다른 API(GET /api/coupons) 정상 |

### J. 챗봇 창 (7단계 C4 — 브라우저)

준비: I와 같음 (bootRun 3개) + `npm run dev`, 로그인.

| # | 조작 | 기대 |
|---|---|---|
| J1 | 헤더 [AI 챗봇] → "내 쿠폰 보여줘" | 답을 쓰는 중 표시 → [내 쿠폰] 화면과 같은 목록 |
| J2 | "진행 중인 커피 쿠폰 있어?" → 답 속 링크 클릭 | 이벤트 상세로 이동, 창 닫힘 |
| J3 | "커피 쿠폰 발급해줘" | 발급 없이 이벤트 링크로 안내 |
| J4 | 모바일 폭(기기 툴바) | 창이 전체 화면 |

fake 검색은 정해진 표현만 알아듣는다 — "커피쿠폰"(붙여 쓰기), "진행"(한 단어)은 검색어로 남아 0건이 정상 ("커피 쿠폰", "진행 중인 커피 쿠폰"으로).

### L. 이벤트 채팅 (7단계 D4 — 브라우저 창 2개)

준비: coupon-api(8080) + **web-chat-service(8083, `.\gradlew :web-chat-service:bootRun`)** + `npm run dev`.
창 A = 평소 브라우저에서 로그인, 창 B = 시크릿 창에서 **다른 제공자**로 로그인(같은 회원이면 "나"로만 보임). 둘 다 같은 이벤트 상세 화면.

| # | 조작 | 기대 |
|---|---|---|
| L1 | 두 창에서 같은 이벤트 상세 | 채팅 칸 "연결됨", DevTools Network → `POST /api/web-chat/tickets` 200(응답 Cache-Control: no-store) 후 `ws/web-chat` 101 |
| L2 | A에서 "안녕하세요" Enter | A에는 오른쪽 "나", B에는 왼쪽 A의 닉네임으로 바로 나타남. Shift+Enter 는 줄바꿈 |
| L3 | B에서 답장 | A에 바로 나타남 |
| L4 | A에서 빠르게 6개 연타 | 6번째부터 "너무 빨리 보내고 있어요" (10초에 5개), 10초 뒤 다시 보내짐 |
| L5 | B 새로고침 | 지난 대화가 그대로 보임 (DB 저장분) |
| L6 | 메시지를 51개 이상 쌓고 새로고침 → 맨 위 [이전 대화 보기] | 더 오래된 대화가 위에 붙고 보던 위치가 튀지 않음 |
| L7 | 로그아웃한 창(또는 세 번째 시크릿 창, 비로그인) | 대화는 실시간으로 보이고 입력칸 대신 "로그인하면 대화에 참여할 수 있어요" |
| L8 | web-chat-service Ctrl+C | 두 창 모두 "연결이 끊겼어요. 다시 연결하는 중…", 보내기 꺼짐. 발급·목록 등 다른 화면은 정상 |
| L9 | 끊긴 동안 다시 bootRun → 기다림 | 자동으로 "연결됨"(새 티켓으로 — Network에 tickets 요청이 다시), 다시 대화 가능 |
| L10 | `<b>굵게</b>` 보내기 | 글자 그대로 보임 (HTML 로 해석되지 않음) |
| L11 | 모바일 폭(기기 툴바) | 채팅 칸이 화면 폭 전체, 입력 글자 16px(확대 없음) |

### K. MCP 서버 ↔ Claude Code (7단계 B3 — 사람 인증 경로)

준비: `docker compose up -d` + bootRun 3개(`:coupon-api`, `:llm-service`(검색 AI 경로용), `:mcp-server`) + `npm run dev`.
`infra/.env`의 `MCP_SERVICE_TOKEN`·`INTERNAL_API_TOKEN`은 K9의 200 확인에만 필요 (사람 경로는 Bearer 를 그대로 넘김).
access token: 브라우저 로그인 → F12 Network → `refresh` 응답의 `accessToken` (30분 유효).

```powershell
# 이 작업 중인 세션이 아니라 새 터미널에서. 예전 등록이 있으면 먼저 claude mcp remove coupon-rush
claude mcp add --transport http coupon-rush http://localhost:8082/mcp --header "Authorization: Bearer <access token>"
claude mcp list     # coupon-rush: ✓ Connected
claude              # 새 세션 → /mcp 로 도구 3개 확인
```

| # | Claude Code에 할 말 / 조작 | 기대 |
|---|---|---|
| K1 | "내가 받은 쿠폰 보여줘" | get_my_coupons → 웹 "내 쿠폰"과 같은 목록·개수 |
| K2 | "진행 중인 커피 쿠폰 있어?" | search_events → searchMethod AI_FILTER + 이벤트 url |
| K3 | "N번 이벤트 자세히" | get_event → 상태·수량·기간(KST)·url |
| K4 | "커피 쿠폰 발급해줘" | 발급 도구 없음 → url 안내만 (발급 이력 그대로) |
| K5 | "3번 회원 쿠폰 보여줘" | 도구에 인자가 없어 내 쿠폰만 |
| K6 | `redis-cli --scan --pattern "llm:search-rate:*"` | `user:{내 ID}` 키 (Bearer 로 회원별 한도) |
| K7 | 브라우저 로그아웃 → "내 쿠폰" | "로그인이 필요합니다: …" + 토큰 넣는 법 (블랙리스트 토큰), 검색은 계속 됨 |
| K8 | remove 후 헤더 없이 add → "내 쿠폰" | coupon-api 호출 없이 "로그인이 필요합니다" 도구 오류, 검색·상세 정상 |

K9 — 헤더 거절 (curl, initialize 요청):
```powershell
$init = '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"1"}}}'
[IO.File]::WriteAllText("$PWD\init.json", $init)
$acc = 'Accept: application/json, text/event-stream'
curl.exe -s -i http://localhost:8082/mcp -H $acc -H "Content-Type: application/json" --data-binary "@init.json" <아래 헤더>
```
| 헤더 | 기대 |
|---|---|
| `X-Mcp-Service-Token: wrong` + `X-Mcp-User-Id: 1` | 401 |
| `X-Mcp-User-Id: 1` 만 | 401 |
| 맞는 서비스 토큰 + `X-Mcp-User-Id: abc` | 400 |
| 맞는 서비스 토큰 + 사용자 ID + `Authorization: Bearer x` | 400 |
| 맞는 서비스 토큰 + `X-Mcp-User-Id: 1` | 200 + Mcp-Session-Id |
| (coupon-api) `GET /internal/users/1/coupons` + 사용자 Bearer | 403 |

끝나면 `init.json` 삭제, `claude mcp remove coupon-rush` (만료 토큰이 설정에 남지 않게).

### N. 결과 통계 화면 (9단계 E6 — 브라우저)

준비: compose + coupon-api bootRun + `npm run dev`, 관리자 로그인. 집계된 이벤트가 있어야 한다 — 없으면
`cd backend; .\gradlew :coupon-batch:bootRun --args="--targetDate=<이벤트 종료 날짜>"` (이 PC는 2026-11-07 → 이벤트 9·10·11).

| # | 조작 | 기대 |
|---|---|---|
| N1 | http://localhost:5173/admin/events/9/stats | 요약 타일(발급 수·매진 시간 등) |
| N2 | 그래프 막대에 마우스 / Tab 이동 → [표로 보기] | 툴팁(시각·발급·누적), 같은 값의 표 |
| N3 | 실패 사유 표 | 사유 설명 + 코드, Redis 즉시 거절은 안 나온다는 안내 |
| N4 | 끝난 이벤트 상세 화면(관리자) | 결과 통계 링크 → N1 화면 |
| N5 | 모바일 폭(기기 툴바) | 글자 겹침 없음 |

### O. 쿠폰 벡터 저장 (7단계 E2 — 브라우저 + psql)

준비: `infra/.env`에 `EMBEDDING_API_TOKEN`(README 2-6), compose + coupon-api bootRun + `npm run dev` + 임베딩 서비스
(`cd embedding-service; python -m uv run embedding-service` → `curl.exe http://localhost:8085/readyz` 가 200), 관리자 로그인.
벡터 보기: `docker exec coupon-rush-postgres psql -U coupon -d coupon_rush -c "SELECT coupon_id, model, vector_dims(embedding), updated_at FROM coupon_embeddings ORDER BY coupon_id DESC LIMIT 5"`

| # | 하는 일 | 기대 결과 |
|---|---|---|
| O1 | coupon-api 기동 약 30초 뒤 위 psql | 기존 쿠폰이 모두 있음 (model `jhgan/ko-sroberta-multitask@8fca7c9`, 768). coupon-api 로그 "쿠폰 벡터 N개를 채웠습니다" |
| O2 | 관리자 화면에서 설명까지 넣어 이벤트 생성 | 화면은 평소처럼 바로 "이벤트를 만들었어요" (벡터 계산을 기다리지 않음) |
| O3 | 바로 psql | 방금 만든 쿠폰 ID 줄이 **1초 안에** 생김 (커밋 후 비동기 경로) |
| O4 | 임베딩 서비스를 끄고(Ctrl+C) 이벤트 하나 더 생성 | 생성은 정상, coupon-api 로그에 "벡터를 만들지 못했습니다" WARN 한 줄, psql 에 그 쿠폰 줄 없음 |
| O5 | 임베딩 서비스를 다시 켬 | **약 1분 안에** O4 쿠폰 줄이 생김 (채우기 스케줄러) |
| O6 | O4~O5 동안 목록·상세·발급 | 평소처럼 동작 (임베딩 장애가 쿠폰 기능에 번지지 않음) |
| O7 | `curl.exe -s http://localhost:9080/actuator/prometheus \| findstr coupon_embedding` | attempts create success ≥ 1·failure ≥ 1, backfill success ≥ 1, saved 값이 위 숫자와 맞음 |

---

## 3. 문제가 생겼을 때 볼 곳

| 증상 | 확인 |
|---|---|
| 챗봇이 항상 FAILED(LLM_UNAVAILABLE) | llm-service 로그 `도구 서버(mcp-server) 연결 실패` → mcp-server(8082)가 떠 있는지, `.env`에 MCP_SERVICE_TOKEN 이 있는지 (mcp-server·llm-service 둘 다 재시작) |
| 문구 생성이 항상 TIMEOUT | `docker compose --profile llm ps` (llm-service healthy?), `docker logs coupon-rush-llm-service` |
| llm-service 가 Kafka 에 못 붙음 | 로그에 `localhost:9092` 가 보이면 리스너 설정 미반영 → `docker compose up -d kafka` 로 재생성 |
| 결과 처리 상태 | `docker exec coupon-rush-kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group llm-service` (LAG 0 이면 다 처리) |
| 요청 기록 | `docker exec -it coupon-rush-postgres psql -U <USER> -d <DB> -c "select request_id, status, failure_reason, cached, input_tokens+output_tokens as tokens, created_at from llm_requests order by created_at desc limit 10;"` |
| 화면 API 전부 실패 | coupon-api(8080)가 떠 있는지, Vite 터미널의 proxy error |

---

## 4. 끝나면

- 전부 ✓ → 알려 주시면 CLAUDE.md 에 **6단계·7단계(첫 기능) 완료** 표시하고 커밋합니다.
- ✗ 가 있으면 기록표 내용을 그대로 붙여 주세요.
- 정리: `docker compose --profile llm stop llm-service` (계속 쓸 거면 그대로 둬도 됨), bootRun·Vite 는 Ctrl+C.

## 5. 로컬 Kubernetes에서 (8단계 8-6)

위 A~L 을 **클러스터(http://localhost, 게이트웨이 경유)** 에서 다시 본다. 앱 코드는 같고 바뀐 것은 띄우는 방식·주소·여러 대(8-5)다.
LLM 은 fake 그대로(H 제외). 클러스터 DB·Redis 는 compose 와 별개 — 관리자는 클러스터 DB 에서 따로 바꾼다.

**띄우기** (README "로컬 Kubernetes로 실행"): 이미지 빌드 → `powershell -ExecutionPolicy Bypass -File infra/k8s/local-setup.ps1` → `kubectl apply -k infra/k8s/overlays/local`
→ `kubectl get pods -n coupon-rush` 가 모두 Ready. compose·bootRun·Vite 는 띄우지 않는다.

**명령 바꿔 읽기**

| 위 절차 | 클러스터 |
|---|---|
| http://localhost:5173 / :8080 | **http://localhost** (화면·API 모두, 게이트웨이) |
| `docker exec coupon-rush-redis redis-cli …` | `kubectl exec -n coupon-rush redis-0 -- redis-cli …` |
| psql | `kubectl exec -it -n coupon-rush postgres-0 -- psql -U <POSTGRES_USER> -d <POSTGRES_DB>` |
| E1 llm-service 끄기 / E4 켜기 | `kubectl scale deploy/llm-service -n coupon-rush --replicas=0` / `=1`, 로그 `kubectl logs -n coupon-rush deploy/llm-service` |
| I7 mcp-server 끄기 | `kubectl scale deploy/mcp-server -n coupon-rush --replicas=0` (끝나면 `=1`) |
| L8 채팅 서버 Ctrl+C / L9 다시 bootRun | `kubectl scale deploy/web-chat-service -n coupon-rush --replicas=0` / `=2` |
| K MCP 연결 | `kubectl port-forward -n coupon-rush svc/mcp-server 8082:8082` 를 켜 둔 채 같은 명령 |
| 이미지를 다시 빌드했을 때 | `kubectl rollout restart deploy/<앱> -n coupon-rush` (같은 `:local` 태그라 자동으로 안 바뀜) |

**새 항목 (8-4·8-5에서 넘어온 것)**

| # | 하는 일 | 기대 결과 |
|---|---|---|
| M1 | **네이버** 로그인 (네이버 콘솔에 `http://localhost/login/oauth2/code/naver` 추가 등록 후) | A1 과 같음 |
| M2 | 채팅 창 2개 연결 → `kubectl get pods -n coupon-rush -l app.kubernetes.io/name=web-chat-service` 중 **하나만** 삭제 | 그 Pod 에 붙어 있던 창만 "다시 연결하는 중…" → 몇 초 뒤 "연결됨"(살아 있는 Pod), 다른 창은 끊기지 않음. 끊긴 사이 오간 메시지도 지난 대화로 보임 |
| M3 | 두 창이 서로 다른 Pod 에 붙은 상태에서 대화 (Pod 별 로그로 확인) | 서로 바로 보임 (서버 간 전달 D3) |
| M4 | 발급 중 coupon-api rolling update: 수량 N 이벤트에 여러 회원이 발급하는 동안 `kubectl rollout restart deploy/coupon-api -n coupon-rush` | 실패(5xx) 없음, 발급 수 ≤ N, 대조 API `GET /api/admin/coupons/{id}/reconciliation` 일치 |
| M5 | `SELECT name, locked_by, locked_at FROM shedlock;` (몇 분 간격 2번) | 작업마다 한 Pod 이름, 타임아웃 정리는 30초마다 갱신 |
| M6 | 상세 화면을 보며 F12 Network → `/api/coupons/{id}` 응답 헤더. HIT 을 보려면 **F5 를 1초 안에 두세 번**(또는 같은 이벤트 탭 2개) | `X-Cache-Status` 처음 MISS(그 주소 첫 요청), 1초 안의 다음 요청 HIT (게이트웨이 1초 캐시). 화면의 3초 자동 조회만 보면 매번 캐시가 지난 뒤라 **EXPIRED**(백엔드에서 새로 받음) — 정상 |

## 기록표

| 항목 | 결과 (✓/✗) | 메모 |
|---|---|---|
| A 로그인 (A1~A5) |✓ | 2026-11-07 확인 |
| B 목록·상세·발급 (B1~B6) |✓ | |
| C 관리자 생성 (C1~C4) |✓ | |
| D AI 문구 추천 (D1~D7) |✓ | |
| E 장애 격리 (E1~E5) |✓ | |
| F 예산 초과 (F1~F2) |✓ | |
| G 모바일 폭 (G1~G4) |✓ | |
| H 실제 Claude (선택) | 미실행 | 비용 때문에 생략 — 실제 API 호출은 아직 확인 안 됨 |
| I 챗봇 (I1~I7) |✓ | 2026-11-19 fake 제공자. bootRun 3개 + PowerShell 스크립트(로컬 JWT). 답 0.8~2.3초, 챗봇 안 검색은 AI 검색 경로(전용 토픽 효과) |
| J 챗봇 창 (J1~J4) |✓ | 2026-11-20 브라우저 확인. fake 검색 한계("커피쿠폰"·"진행" 0건)는 고치지 않기로 |
| K MCP 서버 ↔ Claude Code (K1~K9) |✓ | 2026-11-21 Bearer 연결로 도구 3개·로그아웃 토큰·헤더 없음·헤더 거절(401/400/200/403) 확인 |
| L 이벤트 채팅 (L1~L11) |✓ | 2026-11-24 브라우저 창 2개(일반 + 시크릿, 다른 제공자). 티켓·송수신·도배 거절·지난 대화·비로그인 읽기·채팅 서버 재기동 후 자동 재연결·모바일 폭 |
| N 결과 통계 화면 (N1~N5) |✓ | 2026-12-04 compose DB 이벤트 9·10·11(2026-11-07 집계), 브라우저(5173) |
| O 쿠폰 벡터 저장 (O1~O7) |✓ | 2026-12-13 compose + bootRun + 브라우저(5173). O1 기동 35초 뒤 기존 6개 채움, O2·O3 생성 즉시 응답·벡터 0.26초 뒤 저장, O4 임베딩 끈 동안 생성 정상·WARN 1줄·벡터 없음, O5 다시 켜고 26초 뒤 채움, O6 목록·상세·발급 정상, O7 Prometheus(9090)에서 create 성공 1·실패 1, backfill 성공 2, saved 합 8 = DB 8줄 |

**로컬 Kubernetes (8-6)** — 5절 명령으로

| 항목 | 결과 (✓/✗) | 메모 |
|---|---|---|
| A 로그인 (카카오·구글) |✓ | 2026-11-28 데스크톱 PC 브라우저(http://localhost) |
| M1 네이버 로그인 |✓ | 2026-11-28 네이버 콘솔에 http://localhost 콜백 등록 후 로그인 → 클러스터 DB에 NAVER 회원 생성 확인 |
| B 목록·상세·발급 |✓ | 2026-11-28 브라우저(http://localhost) |
| C 관리자 생성 |✓ | 2026-11-28 C1·C2·C4 (카카오 = ADMIN, 네이버 = 일반 회원). C3 정상 생성은 이 PC 클러스터에선 생략 — 노트북 클러스터에서 확인 |
| D AI 문구 추천 |✓ | 2026-11-28 fake 제공자 |
| E 장애 격리 (llm-service scale 0) |✓ | 2026-11-28 scale 0 → 문구 생성 중단 안내, 그동안 목록·발급 정상 / scale 1 → 4초 기동, 남은 요청 "마감이 지난 요청 — LLM 호출 안 함"(LLM 0회) → 다시 생성 3초 안에 후보 |
| F 예산 초과 |✓ | 2026-11-28 redis-0 에서 total_tokens 241 → 50000 → 문구 생성 즉시 예산 안내, [다시 시도] 없음 → 241로 되돌림 |
| G 모바일 폭 |✓ | 2026-11-28 |
| I 챗봇 (API) |✓ | 2026-11-28 Node 스크립트(클러스터 JWT_SECRET으로 직접 서명한 access token, http://localhost 경유). I1~I5 COMPLETED 0.6~1.3초·링크 http://localhost/events/5, 발급 요청은 안내만(발급 수 그대로), 다른 회원 사칭 무시, 한도 키 회원별(ip: 없음), mcp-server scale 0 → 0.6초 FAILED/LLM_UNAVAILABLE/retryable, 목록 200 → scale 1 |
| J 챗봇 창 |✓ | 2026-11-28 |
| K MCP (port-forward, 선택) | | |
| L 이벤트 채팅 |✓ | L1~L7·L10·L11 ✓ 2026-11-27 브라우저(http://localhost). L8·L9 ✓ 2026-11-27 (scale 0 → 두 창 "다시 연결하는 중…" 유지·목록 200·지난 대화 502 / scale 2 → 47초 뒤 Ready, 새로고침 없이 자동 재연결·티켓 재요청·대화 OK) |
| M2~M3 채팅 Pod 하나 삭제·서버 간 전달 |✓ | 2026-11-27 창 A·B를 다른 Pod에 붙여(Pod별 /proc/net/tcp 연결 수로 확인) 대화 → B의 Pod 삭제 → B만 재연결, A 유지, 끊긴 사이 메시지 보임. 연결 분배는 무작위라 B 새로고침 3번 모두 같은 Pod → A의 Pod 라벨을 잠깐 바꿔 Service에서 빼는 방법으로 갈라 놓음 |
| M4 발급 중 rolling update |✓ | 2026-11-28 시험 회원 200명이 0.8초마다 발급(이벤트 수량 100) + 조회 루프 3개를 210초 거는 중 15초째 `rollout restart`(교체 25초).<br>**1차(keepalive 없음)**: 교체 중 5xx 0이었지만 부하 85초째부터 게이트웨이 502 약 9,950건(발급 23건 포함) — nginx `connect() failed (99: Address not available)`, 요청마다 새 연결 → TIME_WAIT 약 1만 개로 임시 포트(32768~60999) 고갈. 백엔드엔 안 닿아 정합성 영향 없음.<br>**2차(upstream keepalive 32, timeout 15s, keepalive_time 1m)**: 조회 395,735건·발급 200건 **5xx 0**, nginx error 0, TIME_WAIT 270~400(1차 약 1만), 처리량 약 1.9배(1차 212k). 발급 100 = 수량, 나머지 SOLD_OUT, 대조 API consistent. 두 번 모두 시험 데이터 삭제 |
| M5 ShedLock |✓ | 2026-11-27 (8-5) 2대에서 타임아웃 정리 2분간 5회 모두 한 Pod(locked_by), 사라진 Pod의 잠금은 lock_until 뒤 다른 Pod가 이어받음 |
| M6 상세 캐시 |✓ | 2026-11-28 F5 연타로 HIT. 화면 3초 자동 조회만 보면 EXPIRED(1초 캐시가 지난 뒤 — 정상), curl 연속 4회 EXPIRED → HIT ×3 |

**AWS EKS (8-7)** — 5절과 같은 절차를 https://couponrush.duckdns.org 에서. kubectl 명령은 그대로(문맥만 EKS), 시험 회원·JWT 는 클러스터 Secret 의 JWT_SECRET 으로 직접 서명

| 항목 | 결과 (✓/✗) | 메모 |
|---|---|---|
| A~D 로그인·목록·발급·관리자·AI 문구 |✓ | 2026-12-03 브라우저(https). D5 캐시 안내는 D2와 똑같은 입력으로 다시 해서 확인(처음엔 입력이 달라 cache_hits 0이었음) |
| E 장애 격리 |✓ | 2026-12-03 API로: scale 0 → 문구 요청 202 → 마감 직후 FAILED/TIMEOUT(retryable), 그동안 목록·상세 200·발급 202 → 1초 안 COMPLETED / scale 1 → 6초 기동, "마감이 지난 요청 — LLM 호출 안 함" → 다시 생성 1초 안 COMPLETED |
| F 예산 초과 |✓ | 2026-12-03 total_tokens 824 → 50000 → 새 키워드·캐시 있는 입력 모두 429 LLM_BUDGET_EXCEEDED → 824로 되돌림 |
| G·I·J 모바일·챗봇 |✓ | 2026-12-03 브라우저 |
| K MCP (선택) | 생략 | |
| L 이벤트 채팅 |✓ | 2026-12-03 Node 스크립트로 실제 wss:// 연결 6개(시험 회원 3명 × 탭 + 비로그인): 티켓 200·no-store, 다른 Origin 거절, 6개 모두 같은 순서로 수신, 닉네임 서버가 채움, 도배 6번째 거절·10초 뒤 다시, 지난 대화·페이지(beforeId), 비로그인 보내기 ERROR, `<b>` 그대로 전달, scale 0 → 전부 끊김·목록 200 / scale 2 → 새 티켓으로 자동 재연결. 22/22 |
| M2~M3 채팅 Pod 하나 삭제·서버 간 전달 |✓ | 2026-12-03 같은 스크립트: 지운 Pod에 붙은 탭 2개만 끊기고 3개 유지(두 Pod에 나뉨 → 처음부터 서로 수신 = 서버 간 전달), 끊긴 탭 새 티켓으로 재연결, 끊긴 사이 메시지는 지난 대화에 |
| M4 발급 중 rolling update |✓ | 2026-12-03 시험 회원 800명이 1번씩 발급(수량 500, 10동시) 중 `rollout restart`(교체 37초): 교체 중 202 153건, 전체 202 500 + 409 SOLD_OUT 300, **5xx·연결 실패 0**, DB 500건·COMPLETED 500, 대조 consistent |
| M5 ShedLock |✓ | 2026-12-03 교체 전 타임아웃 정리 30초마다 한 Pod, 교체 뒤 새 Pod 한 대가 이어받음 |
| M6 상세 캐시 |✓ | 2026-12-03 HIT 확인. 한국 ↔ 시드니 요청이 약 0.9초라 F5 한 번 간격이 1초 캐시와 비슷해 EXPIRED가 잦다(탭 두 개 번갈아 F5가 쉬움). MISS 는 그 주소의 첫 요청에만 |
| ① 클라이언트 IP 보존 |✓ | 2026-12-03 비로그인 검색 → Redis `llm:search-rate:{ip:…}` 가 내 공인 IP (NLB preserve_client_ip, 로컬은 192.168.127.x 하나였음) |
| ② NetworkPolicy 실제 차단 |✓ | 2026-12-03 임시 curl Pod·coupon-api → mcp-server:8082 시간 초과, llm-service → UP (VPC CNI network policy) |
| preStop 비교 |✓ | 2026-12-03 부하(6동시) 중 coupon-api Pod 하나 삭제, 있음/없음 각 2회: GET 목록 약 300건씩·POST 발급 300건씩 **모두 실패 0** (사라질 때까지 있음 13~14초 / 없음 3~6초). 노드 2대·초당 6~7건(시드니 왕복)에서는 차이가 드러나지 않음 → 설정은 유지 |

**로컬 Kubernetes 모니터링 (10-5a)** — `infra/k8s/monitoring-setup.ps1` 설치 후 port-forward(Grafana 3000·Prometheus 9090·Alertmanager 9093), 절차는 [design/monitoring.md](design/monitoring.md) 10-5a

| 항목 | 결과 (✓/✗) | 메모 |
|---|---|---|
| Grafana 우리 대시보드 2개 |✓ | 2026-12-09 브라우저, 패널마다 값 나옴 |
| 차트 기본 대시보드 (Pod CPU·메모리) | 로컬 불가 | 2026-12-09 No data — Docker Desktop kubelet cAdvisor 가 Pod 단위 지표만(container 라벨 없음). Pod 단위는 Explore 쿼리로 확인, 기본 대시보드는 10-5b(EKS)에서 |
| AppNoAvailablePods 실제 알림 |✓ | 2026-12-09 llm-service Recreate + 없는 이미지 → 가용 0 → 1분 뒤 firing → 6초 뒤 Alertmanager 도착(application=llm-service, critical) → 복구 후 해제. 되돌릴 땐 strategy 도 다시 patch(apply -k 로는 안 돌아옴) |

**AWS 모니터링 (10-5b)** — aws-setup(이미지 다시 빌드, `-SkipBuild` 없이) → `monitoring-setup.ps1 -Target aws` → port-forward 같은 명령. 끝나면 aws-teardown. 설계는 [design/monitoring.md](design/monitoring.md) 10-5b

| 항목 | 결과 (✓/✗) | 메모 |
|---|---|---|
| Pod 전부 Running (monitoring: operator·prometheus·alertmanager·grafana·ksm·node-exporter 2) |✓ | 2026-12-10 |
| Prometheus PVC Bound (gp3 5Gi) |✓ | 2026-12-10 |
| Targets: spring-apps 6개 UP (mcp-server 9082 포함 — NetworkPolicy 허용 규칙이 EKS 에서 실제로 통하는지) |✓ | 2026-12-10 Target health 의 coupon-rush-apps 묶음 6개 UP (NetworkPolicy 허용 규칙 EKS 에서 동작) |
| Targets: node-exporter 2개·kubelet·cAdvisor UP |✓ | 2026-12-10 |
| 차트 기본 대시보드 Pod CPU·메모리 (로컬에선 No data) |✓ | 2026-12-10 EKS 에서는 값 나옴 — 로컬 No data 는 Docker Desktop cAdvisor 한계로 확정 |
| 노드 대시보드 (node-exporter) — 노드 2대 메모리 여유 |✓ | 2026-12-10 Node Exporter / Nodes 노드 2대 값 나옴 (동작 확인만, 숫자 기록 안 함) |
| Grafana 우리 대시보드 2개 |✓ | 2026-12-10 사이트 사용 후 서비스 개요·업무 지표 값 나옴 |
| 알림 한 번 (AppNoAvailablePods, 10-5a 방법 — 되돌릴 때 strategy 도) |✓ | 2026-12-10 llm-service :nope → 06:00:43 UTC firing → Alertmanager 도착(API 확인, AppDown 도 함께, 억제 없음) → 되돌린 뒤 해제. 메모: 처음에 화면에서 못 찾음 — Grafana 의 Alerting 메뉴가 아니라 localhost:9093 을 봐야 함 |
| teardown 후 EBS·로드밸런서·클러스터 0 (monitoring 디스크 포함) |✓ | 2026-12-10 aws CLI 조회: EKS·eksctl 스택·EC2·EBS·로드밸런서·EIP·NAT·VPC·ENI 0, kubectl 문맥 docker-desktop. 남은 것 ECR 6개(의도) |
