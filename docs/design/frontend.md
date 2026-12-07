# 프론트엔드

토큰 처리는 [auth.md](auth.md).

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## 프론트엔드 (6단계)
frontend/ — Vite 6 + React 19 + TypeScript, react-router-dom 7, @tanstack/react-query 5, axios. 버전은 package.json에 고정.

**코드 구조** (src/)

| 폴더 | 내용 |
|---|---|
| api/ | axios 호출·응답 타입(coupons, admin, auth, llm, search, chatbot, webChat(STOMP 연결 포함)), client.ts(인터셉터), tokenStore.ts, queryKeys.ts, errors.ts(에러 코드 → 메시지) |
| hooks/ | useEvents, useIssueCoupon(발급 상태 머신), useMyCoupons, useServerClock, useAdminEvents, useEventCopy(문구 생성 상태 머신), useEventSearch(자연어 검색), useChatbot(챗봇), useWebChat(이벤트 채팅) |
| components/ | Header, QueryState(로딩·에러·빈 상태), Spinner, StatusBadge, IssuePanel, ErrorBoundary, EventCopyPanel(AI 문구 추천), ChatbotPanel(챗봇 창), WebChatPanel(이벤트 채팅) |
| pages/ | EventList, EventDetail, MyCoupons, AdminEventCreate, Login, OAuthCallback, NotFound |
| auth/ | AuthContext(세션 상태), ProtectedRoute(로그인 필요), AdminRoute(ADMIN 필요) |
| utils/ | format(날짜·카운트다운), eventForm(관리자 폼 검증·변환) |

- **서버 데이터는 TanStack Query로만** (useState에 서버 응답을 복사하지 않는다). 키는 api/queryKeys.ts에서만 만든다.
  로딩·에러·빈 상태는 components/QueryState로 통일 (에러 문구 + [다시 시도] = refetch).
- **에러 메시지는 api/errors.ts에서만** — 백엔드 ErrorCode / FAILED 사유와 1:1. isFinalRejection(소진·이미 발급·기간 아님·없음)은 재시도 버튼 없음.

### 화면 흐름

| 경로 (src/routes.ts) | 화면 | 접근 | API |
|---|---|---|---|
| `/` (`?q=` 검색) | 이벤트 목록 (상태 뱃지 오픈 전/진행 중/종료, 남은 수량) + 자연어 검색창 | 공개 | GET /api/coupons, POST /api/coupons/search, GET /api/coupons/search/{id} |
| `/events/:id` | 상세: 기간·남은 수량·카운트다운·[발급 받기] + 이벤트 채팅 | 공개 (발급·채팅 보내기만 로그인) | GET /api/coupons/{id} (3초마다), POST .../issue, GET /api/issue-requests/{id}, POST /api/web-chat/tickets, ws /ws/web-chat, GET /api/web-chat/rooms/{id}/messages |
| `/me/coupons` | 내 쿠폰 | 로그인 | GET /api/users/me/coupons |
| `/admin/events/new` | 이벤트 생성 폼(설명 포함) + AI 문구 추천 + Redis 재고 적재 확인 | ADMIN | POST /api/admin/coupons, GET .../reconciliation, POST /api/admin/llm/event-copy, GET /api/admin/llm/requests/{id} |
| `/admin/events/:id/stats` | 결과 통계(9단계): 요약·시간대별 발급 그래프·실패 사유 (끝난 이벤트 상세의 관리자 링크) | ADMIN | GET /api/admin/coupons/{id}/stats |
| `/login` | 카카오·네이버·구글 버튼 | 공개 | (페이지 이동) /oauth2/authorization/{provider} |
| `/oauth/callback` | 로그인 완료 처리 후 원래 화면으로 | 공개 | POST /api/auth/refresh |
| 그 외 | NotFoundPage (없는 이벤트·/events/abc 포함) | 공개 | — |

```
목록 → 상세 ─[발급 받기]─ 비로그인 → /login (state.from 기억) → 제공자 → /oauth/callback → 상세로 복귀
                        └ 로그인 → 202 → 폴링 → 완료 → [내 쿠폰 보기]
```
- 헤더: 이벤트 / 내 쿠폰(로그인 시) / 이벤트 만들기(ADMIN) 메뉴, 닉네임 + 로그아웃 또는 로그인 링크.
- ProtectedRoute: 세션 복원 중(loading)에는 "확인 중"을 보여 주고 기다린다 (새로고침 때 로그인 화면으로 깜빡 튕기지 않게).
  AdminRoute는 화면 숨김용일 뿐, 실제 권한 검사는 백엔드(/api/admin/** = ROLE_ADMIN).
- 에러: API 에러는 Query error 상태 → QueryState / 화면별 안내. 렌더링 예외는 ErrorBoundary
  (App 안: resetKey=pathname으로 이동하면 복구, main.tsx 바깥: 최후 안전망). 없는 이벤트(404)는 재시도하지 않고 NotFoundPage.
- 관리자 폼(utils/eventForm): 검증은 백엔드 CouponCreateRequest와 같게 (이름 1~100자, 수량 정수 1~1,000,000, 시작 < 종료)
  + 종료가 이미 지났으면 막음. 첫 제출 전에는 에러를 띄우지 않고, 제출 후에는 입력마다 재검증. datetime-local(PC 시간대) → toISOString(UTC).
  서버 400 INVALID_INPUT은 서버 message(필드별 사유)를 그대로 표시(errors.formErrorMessageOf). 생성 후 대조 API로 Redis 적재 확인(없으면 stock/sync 안내).
- 반응형: 600px 이하에서 gutter 16px, 헤더 줄바꿈(로고 첫 줄), 상세의 발급 버튼은 화면 하단 sticky(safe-area 포함),
  입력 글자 16px(iOS 확대 방지), 긴 이름 overflow-wrap: anywhere, 카운트다운 tabular-nums.

### AI 문구 추천 (7단계, components/EventCopyPanel + hooks/useEventCopy)
```
[문구 생성] (키워드 1~200자, 톤 4종, 폼의 총 수량 + 올바를 때만 기간) ─ POST /api/admin/llm/event-copy
   ├─ 429 LLM_RATE_LIMITED / LLM_DAILY_LIMIT_EXCEEDED / LLM_BUDGET_EXCEEDED, 503 → rejected (일·예산 소진은 [다시 시도] 없음)
   └─ 202 → GET /api/admin/llm/requests/{id} 2초 폴링 (화면 타임아웃 75초 = 서버 마감 60초 + 여유)
         ├─ COMPLETED → 후보 3개 [이 문구 쓰기] → 폼의 이름·설명을 채움 (cached면 "같은 입력의 문구" 안내) + [다시 생성](regenerate)
         └─ FAILED → llmFailureMessage(사유), retryable 일 때만 [다시 시도]
```
- **결과는 제안일 뿐 — 자동 저장 없음.** 고르면 폼 칸만 채우고, 관리자가 고친 뒤 [이벤트 만들기]를 눌러야 POST /api/admin/coupons(description 포함).
- useEventCopy는 useIssueCoupon과 같은 구조(상태는 mutation + query에서 계산, inFlight ref로 연타 방지, 타임아웃은 "끝났는지"만 의존).
  EVENT_COPY_POLLING(2s/75s)은 화면 테스트에서 짧게 바꾸고, useEventCopy.test.tsx는 가짜 시계로 실제 값 검증.
- 메시지는 api/errors.ts의 LLM_* 코드와 llmFailureMessage(LLM_UNAVAILABLE·BUDGET_EXCEEDED·INVALID_OUTPUT·CONTENT_REFUSED·TIMEOUT·PUBLISH_FAILED).
- 설명: 폼 textarea(maxLength 500, 검증 500자), 비우면 null로 보냄. 상세·생성 완료 화면에 표시(white-space: pre-line).

### 자연어 검색 (7단계 A4, pages/EventListPage + hooks/useEventSearch + api/search)
```
검색창 [검색] → URL ?q=질문 (공백 정리, 비우면 q 제거 = 전체 목록)
  useQuery ['event-search','query',q]: POST /api/coupons/search (재시도 없음, 5분 재사용 — 상세 → 뒤로 와도 다시 접수 안 함)
   ├ FALLBACK → 키워드 검색 결과 + 이유 안내(searchFallbackMessage) + 단어 칩
   └ PENDING  → useQuery ['event-search','request',id] 1초 폴링 → COMPLETED(AI 조건 칩 + 결과) / FALLBACK
                 화면 대기 25초(서버 마감 15초 + 여유) 넘게 PENDING → "다시 검색" / 접수·조회 실패 → 에러 + [다시 검색]
```
- **대체 검색은 서버가 한다** — 화면은 status(PENDING/COMPLETED/FALLBACK)만 보고 그린다. FALLBACK도 정상 결과(경고 색 안내만).
- 검색어를 URL에: 뒤로 가기·공유·새로고침에 같은 검색. 입력칸은 URL이 바뀌면 따라간다.
- 접수(POST)를 mutation이 아니라 useQuery로: 데이터를 바꾸지 않는 조회이고, 질문별 캐시로 같은 질문 재접수(한도·비용)를 막는다.
- 조건 칩(utils/searchFilter.describeFilter): 단어 "커피", 상태(StatusBadge의 STATUS_LABELS, 여러 개면 "또는"), 기간은 [from, to)를
  양끝 포함 날짜로(to - 1ms → "이번 주에 끝나는" = "11월 9일 ~ 11월 15일"), 남은 수량. 빈 조건이면 "조건 없이 전체".
- 결과 카드는 목록과 같은 EventList. 모바일은 입력칸 한 줄 + 버튼 아래 줄.
- 테스트: pages/EventSearch.test.tsx(조건 표시·폴링·접수 FALLBACK·폴링 TIMEOUT·결과 없음/전체 보기·빈 조건·에러 재시도·화면 타임아웃·빈 검색),
  utils/searchFilter.test.ts(날짜는 PC 시간대 0시로 만들어 시간대와 무관).

### 챗봇 창 (7단계 C4, components/ChatbotPanel + hooks/useChatbot + api/chatbot)
```
헤더 [AI 챗봇] (로그인 시만) → ChatbotPanel (App 이 user.id 를 key 로 렌더 — 회원이 바뀌면 상태 초기화)
  대화방 고르기: sessionStorage coupon-rush:chatbot-session:{회원 ID} → 없으면 GET /api/chatbot/sessions 의 최근 방 → 없으면 첫 질문 때 POST 로 만듦
               저장한 방이 404(CHATBOT_SESSION_NOT_FOUND)면 잊고 최근 방을 다시 고른다
  질문: POST .../turns (202) → 대화방 GET 다시 → 마지막 턴이 PENDING 이고 마감 + 15초 전이면 1초마다 GET (그 밖엔 폴링 없음)
```
- 대화 내용은 Query(['chatbot','sessions',id])에만, 화면 state는 "보는 방 ID"와 "[새 대화] 눌림"뿐. 화면이 따로 타임아웃을 판단하지 않는다 —
  서버가 마감(60초) 뒤 조회 때 TIMEOUT으로 끝내므로 그 응답을 그린다 (마감 + 15초는 서버가 응답하지 않을 때의 안전장치).
- 답 기다리는 중에는 보내기·[새 대화]·[다시 보내기]를 막는다(서버도 409 CHATBOT_TURN_IN_PROGRESS). 연타는 inFlight ref로 렌더 전에 막는다.
- **답 속 주소 → 링크(linkify)**: HTML로 넣지 않고 글자 조각 + `<Link>`/`<a>` 요소로만 만든다(dangerouslySetInnerHTML 금지 — 답에 무엇이 와도 스크립트가 안 됨).
  같은 사이트(origin) 주소는 `<Link>`로 화면 이동 후 창을 닫고, 바깥 주소는 새 탭 + noopener.
- 메시지: api/errors.ts의 CHATBOT_* (접수 거절)와 chatbotFailureMessage(FAILED 사유). Enter = 보내기, Shift+Enter = 줄바꿈, 한글 조합 중 Enter 무시, Esc = 닫기.
- 플로팅 버튼이 아니라 헤더 버튼: 모바일 상세의 sticky [발급 받기]를 가리지 않게. 모바일(600px 이하)은 창이 전체 화면.
- 테스트(ChatbotPanel.test.tsx): 비로그인 버튼 없음, 첫 질문(방 생성 → PENDING 동안 보내기 막힘 → 답·내부 링크), 최근 방 이어 보기, 저장한 방 404 → 최근 방,
  실패 사유·다시 보내기(retryable만), 접수 거절 메시지, 새 대화, 닫기/Esc, linkify가 HTML을 글자로 둠.
- 테스트 메모: EventPages "중복 클릭" 테스트의 `expect(button).toBeDisabled()`가 클릭 직후 동기 검사라 App이 useAuth를 읽게 되자 깨졌다 —
  버튼 모양은 다음 렌더에서 바뀌므로 waitFor로, 중복 요청 방지는 requestIssue 1회 호출로 검증한다.

### 이벤트 채팅 (7단계 D4, components/WebChatPanel + hooks/useWebChat + api/webChat)
```
상세 화면 (로그인 확인이 끝난 뒤 — loading 중엔 그리지 않음, key = 이벤트 ID)
  connectWebChat(eventId, 로그인?) ─ beforeConnect: 로그인이면 POST /api/web-chat/tickets → CONNECT ticket 헤더 (실패하면 읽기만으로 연결)
    onConnect → SUBSCRIBE /topic/events/{id} (+ 로그인 연결이면 /user/queue/errors) → 연결 횟수 +1
  연결 1회차 → 지난 대화 useInfiniteQuery ['web-chat','history',id] (첫 페이지 = 최신 50, [이전 대화 보기] = beforeId)
  2회차 이상(다시 연결) → 지난 대화 refetch (pub/sub 은 끊긴 동안 메시지를 남기지 않지만 DB 에는 있다)
  화면 = 지난 대화(오래된 페이지부터) + 실시간 메시지, messageId 로 한 번만 (mergeMessages)
```
- **STOMP 연결은 api/webChat.ts 안에만**(connectWebChat → {send, close}) — 훅·화면은 stompjs를 모르고, 테스트는 이 함수 하나만 대역으로 바꾼다.
  test/setup.ts가 모든 테스트에서 connectWebChat·fetchWebChatHistory를 vi.fn으로 막는다(상세 화면이 실제 WebSocket을 열지 않게). 연결 코드 테스트는 vi.unmock + stompjs 대역.
- 티켓은 **연결할 때마다 새로**(beforeConnect — 1회용·30초). beforeConnect 안 예외는 stompjs가 연결·재연결을 멈추므로 전부 안에서 잡는다.
  티켓 거절(만료)은 서버 ERROR + 연결 종료 → 자동 재연결이 새 티켓으로. 로그인 상태가 바뀌면(userId) 연결을 새로 맺는다.
- 재연결: 지수 백오프 1초 → 30초(서버 재시작 때 모든 탭이 동시에 두드리지 않게), 하트비트 10초(서버와 같게).
- 지난 대화 조회는 apiClient가 아니라 맨 axios — 공개 API라 JWT를 채팅 서버에 보내지 않는다(채팅 서버는 JWT를 모르는 서비스).
  staleTime Infinity·창 포커스 재조회 끔(다시 읽는 때 = 다시 연결됐을 때), gcTime 0(다른 이벤트에 갔다 오면 새로).
- 실시간 메시지는 소켓에서만 오므로 state(최근 500개). 서버 데이터 규칙(Query로만)의 예외 — 지난 대화는 Query.
- 보내기: 앞뒤 공백 제거, 글자 수는 코드 포인트(서버와 같은 기준, textarea maxLength는 UTF-16이라 안 씀), 450자부터 글자 수 표시, 500 넘으면 버튼 꺼짐.
  내 메시지는 따로 그리지 않고 방 구독으로 돌아온 것을 그린다(서버가 정한 순서·시각 그대로). 거절은 /user/queue/errors → webChatRejectionMessage, 다음 보내기 때 지움.
- 스크롤: 맨 아래(48px 안)를 보고 있을 때만 새 메시지를 따라 내려감, 내가 보내면 항상 맨 아래, [이전 대화 보기]는 붙이기 전 "맨 아래까지 거리"를 지켜 보던 위치 유지(useLayoutEffect).
  "위로 올리면 자동 로드" 대신 버튼 — 단순하고 테스트 가능(jsdom에 IntersectionObserver 없음).
- 본문은 글자로만(React 텍스트 노드, white-space: pre-line). 내 메시지 판단 = senderId === 로그인 회원 ID.
- **Vite 프록시 순서**: 적은 순서대로 처음 맞는 규칙(vite 6 for...in) → /api/web-chat/rooms·/ws/web-chat(ws: true)을 /api보다 먼저. changeOrigin 끔 —
  채팅 서버가 Origin(5173)을 허용 목록과 비교하고, 프록시는 브라우저 Origin을 그대로 넘긴다. /api/web-chat/tickets 는 8080 그대로.
- 한계: 끊긴 동안 50개가 넘게 오가면 다시 읽은 최신 페이지와 그 전 사이가 빌 수 있다(위로 [이전 대화 보기]를 누르면 채워짐). 구독 SUBSCRIBE가 서버에 등록되기 전
  수 ms 사이의 메시지는 놓칠 수 있다(RECEIPT로 기다리면 없앨 수 있으나 단순 브로커가 SUBSCRIBE 영수증을 보장하지 않아 보류).

### 결과 통계 (9단계 E6, pages/AdminEventStatsPage + components/IssueTimelineChart + utils/stats)
- 값은 coupon-batch가 끝난 다음 날 새벽에 만든 **확정 결과** — 화면은 다시 읽지 않는다(staleTime 1분, 포커스 재조회 끔). 집계 전이면 "새벽 3시 배치 뒤" 안내.
- 그래프: 차트 라이브러리 없이 SVG 하나(막대 하나 = 1분). 서버는 발급이 있던 분만 주므로 **빈 분을 0으로 채운다**(빼면 "1분에 다 나감"과 "3시간에 걸침"이 같은 모양).
  120개를 넘으면 5·10·30분… 구간으로 묶음(toBuckets). 계열 하나라 범례 없음·색 #257de0 하나(dataviz 검사기 통과), 막대 ≤ 24px·위만 둥글게,
  누적은 눈금이 달라 같은 축에 겹치지 않고 툴팁·"표로 보기"에만(축 두 개 금지). 막대마다 넓은 투명 영역 + tabIndex로 마우스·키보드 모두 툴팁.
- 실패 사유는 관리자용 설명(errors.failureReasonAdminLabel) + 코드. 소진·이미 발급 같은 Redis 즉시 거절은 기록이 없어 안 나온다고 화면에 적어 둠.
- 백엔드: coupon/stats/CouponStatsQuery(JdbcTemplate — 배치가 쓰는 표라 엔티티 없음), 세 SELECT를 REPEATABLE READ 한 트랜잭션으로(배치 재집계와 섞이지 않게).

### 발급 폴링 구조 (hooks/useIssueCoupon)
```
[발급 받기] ─ useMutation: POST /api/coupons/{id}/issue
   ├─ 409/400/503 → rejected(code)      즉시 거절 (Redis 판정). 소진·이미 발급·기간 아님은 재시도 버튼 없음
   ├─ 201 (sync 모드) → completed       폴링 없음
   └─ 202 + requestId → pending
         └─ useQuery(['issue-requests', id]) refetchInterval:
              PENDING(또는 첫 응답 전) → 1초 후 다시 / COMPLETED·FAILED → false (중단)
              ├─ COMPLETED → completed  → ['events'], ['my-coupons'] 무효화
              ├─ FAILED    → failed(reason)  DB 저장 실패, Redis는 보상됨 → 다시 시도 가능 (COUPON_ALREADY_ISSUED 사유는 제외)
              ├─ 30초 동안 PENDING → timeout   폴링 중단 + "내 쿠폰에서 확인" (서버는 계속 처리 중일 수 있어 재시도 버튼 없음)
              └─ 조회 자체 실패(재시도 2회 후) → lost
```
- 폴링을 고른 이유: 결과는 보통 수백 ms~수 초 안에 나오고 한 사람당 한 번이라 1초 폴링으로 충분 (SSE/WebSocket은 연결 유지 비용·인프라가 더 든다).
  대규모 트래픽에서는 간격 백오프나 푸시로 바꾸는 것이 개선 후보.
- 상태는 서버 데이터(mutation + query)에서 **계산**한다 — 별도 useState로 결과를 복사하지 않는다. 화면 상태는 requestId, timedOut, inFlight뿐.
- 중복 클릭 방지: useRef(inFlight)로 렌더링 전 연타까지 막고(isPending은 다음 렌더에서야 바뀜), 버튼은 submitting/pending/최종 결과에서 disabled.
- 타임아웃 타이머는 202를 받은 순간부터 잰다 (의존성은 "끝났는지"만 — pollStatus로 두면 첫 응답 때 타이머가 다시 시작되는 버그가 있었다).
- 간격·타임아웃은 ISSUE_POLLING 객체 (화면 테스트에서 짧게 바꿈).
- **오픈 시각**: useServerNow(serverTime)로 서버-PC 시계 차이를 보정한 "지금"을 1초마다 계산 → statusAt(event, now)로 상태를 다시 계산해
  카운트다운과 버튼 활성화를 서버 시각에 맞춘다 (PC 시계가 틀려도 됨, 최종 판정은 서버). 상세는 3초마다 다시 조회(남은 수량), 0이면 누르기 전부터 "소진".

### 실행 방법
1. `cd infra; docker compose up -d` (Postgres 5432, Redis 6379, Kafka 9092)
2. `cd backend; .\gradlew :coupon-api:bootRun` → 8080 (infra/.env를 읽음)
3. `cd frontend; npm install; npm run dev` → http://localhost:5173 (프론트는 환경변수 없음, 프록시 대상은 vite.config.ts의 BACKEND)
- 테스트 / 빌드: `npm test` / `npm run build` (tsc 타입 검사 + vite build). 자세한 순서·환경변수는 README.md.

### 테스트 메모
- Vitest + Testing Library + jsdom. client.test.ts는 axios-mock-adapter로 인터셉터 검증.
- vitest 4 (2026-11-25, 3 → 4): restoreMocks가 vi.spyOn만 되돌려서 vite.config.ts에 mockReset: true를 함께 둔다(빼면 vi.fn 호출 기록이 다음 테스트로 넘어가 23개 실패).
  타입 없는 vi.fn()은 함수 타입 자리에 못 넣는다 → vi.fn<타입>() (api/webChat.test.ts).
  AuthFlow / EventPages / AdminPages / AppShell(에러 바운더리·404)은 api 모듈을 vi.mock으로 대체 (test/renderApp.tsx: Provider 구성 + apiError 헬퍼).
- routes.test.ts는 node 환경(esbuild가 jsdom에서 안 돎).
- hooks/useIssueCoupon.test.tsx는 가짜 시계로 실제 값(1초 간격·30초 타임아웃) 검증. 가짜 시계에서는 TanStack Query의 notifyManager
  (setTimeout 0 배치)가 밀려 캐시는 바뀌었는데 리렌더가 안 되므로 notifyManager.setScheduler(cb => cb())로 바꾸고 afterEach에서 되돌린다.
- React는 자식 effect를 부모보다 먼저 실행한다 (콜백 페이지의 refresh가 AuthProvider 복원보다 먼저 호출됨).
  실제로는 single-flight라 같은 결과를 공유하지만, mock으로 호출 순서별 응답을 다르게 주면 테스트가 엇갈린다.
- 실제 소셜 로그인(제공자 화면)은 자동 테스트하지 않는다 — 수동 확인.
