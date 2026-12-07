# 쿠폰 발급 — API · Redis · Kafka

실험·측정 리포트는 [../concurrency-notes.md](../concurrency-notes.md).

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## 쿠폰
- API: GET /api/coupons(목록, 공개), GET /api/coupons/{id}(공개), POST /api/coupons/{id}/issue, GET /api/users/me/coupons,
  POST /api/admin/coupons(ROLE_ADMIN). 발급자는 토큰에서만 꺼낸다 (바디로 userId 받지 않음).
  화면 용어 "이벤트" = 백엔드 coupons 한 행 (API 경로는 /api/coupons 유지).
- description(V6, 선택, 최대 500자): 관리자가 직접 쓰거나 LLM 문구 후보를 골라 고친 값 — 서버는 출처를 구분하지 않고, LLM 결과를 자동 저장하지 않는다.
  Coupon.DESCRIPTION_MAX == EventCopyCandidate.DESCRIPTION_MAX (CouponTest가 검사 — 후보를 그대로 넣어도 넘치지 않게).
- 조회 응답(CouponResponse)에 status(UPCOMING/OPEN/ENDED, 서버 Clock 기준)와 serverTime 포함.
  remainingQuantity는 Redis 재고 우선(판정 기준, 비동기 모드에서 DB 카운터는 컨슈머만큼 늦음), 없으면 DB.
  목록은 오픈 시각 최신순 50개, Redis 재고는 MGET 한 번(RedisCouponStock.getStocks).
- 발급 방식은 coupon/issue/ 의 CouponIssuer 구현체 (REDIS 기본, CONDITIONAL_UPDATE, PESSIMISTIC_LOCK, OPTIMISTIC_LOCK).
  CouponIssueService가 app.coupon.issue.strategy(환경변수 COUPON_ISSUE_STRATEGY)로 골라 위임한다.
  공통 검증/저장(exists 빠른 실패, 기간·소진 검사, 유니크 위반 → COUPON_ALREADY_ISSUED)은 CouponIssueSupport.
  새 방식 = IssueStrategy 값 + CouponIssuer 구현체 (테스트·benchmark는 enum 기준으로 자동 포함).
- 트랜잭션은 각 CouponIssuer가 직접 관리한다. CouponIssueService.issue는 @Transactional이 아니다
  (낙관적 락은 재시도마다 TransactionTemplate으로 새 트랜잭션을 연다. 바깥 트랜잭션 안에서 호출하면 예외).
- Coupon.increaseIssuedQuantity()(메모리 +1)는 비관적 락(FOR UPDATE) 또는 @Version으로 보호될 때만 쓴다.
  단독 사용 = 3단계 순진한 구현(lost update). 조건부 UPDATE는 version도 함께 올린다 (방식이 섞여도 충돌 감지).
- 중복 발급 최종 판정은 uk_coupon_issues_coupon_user 유니크 제약, 예외로 롤백되며 차감도 취소.
  낙관적 락이 재시도(기본 100회)를 넘기면 COUPON_ISSUE_CONFLICT(409).
- 엔티티 Atomic 필드, @Transactional + synchronized, 인메모리 AtomicInteger는 해결책이 아니다
  (요청마다 엔티티 객체가 다름 / 커밋 전에 락 해제 / 서버 여러 대에서 깨짐). 이유는 docs/concurrency-notes.md.
- CouponIssue는 Coupon/User를 @ManyToOne 없이 ID로만 참조 (발급 경로 단순화, 4~5단계 쓰기 경로 교체 대비).
- 발급 기간은 [issueStartAt, issueEndAt) — 시작 포함, 종료 미포함.

## Redis 발급 (4단계, 기본 방식) — 상세: docs/concurrency-notes.md 4장
코드: coupon/stock/ (RedisCouponStock = Redis 재고 저장소, RedisIssueResult), coupon/issue/ (RedisCouponIssuer, RedisIssueRejections), 스크립트: resources/redis/*.lua
- 패키지 (2026-11-16 정리): 재고는 발급 외에도 목록 조회(CouponService)·대조 점검·async가 함께 쓰므로 coupon/stock/에 둔다
  (예전 coupon/issue/redis/에 있을 때는 발급과 무관한 대조 점검·목록 조회가 **발급 구현의 내부 패키지에 의존**했다 — 형제 기능 사이의 잘못된 의존).
  패키지는 기술(redis)이 아니라 역할로 나눈다. 규칙은 ArchitectureTest(ArchUnit)가 검사한다.
  남은 구조 한계: 상위 coupon 패키지에 도메인(Coupon·CouponIssue·Repository)과 애플리케이션(Service·Controller)이 섞여 있어
  coupon ↔ coupon.issue/stock/search/dto 순환 의존이 있다 (하위는 도메인 때문에 위를, 서비스는 하위 기능 때문에 아래를 본다).
  없애려면 도메인을 coupon/domain으로 내리면 된다 — 파일 이동이 커서 보류(2026-11-17).

**설계 (발급 흐름)**
1. `coupon-issue.lua` 한 번 호출 (원자적, DB 접근 없음): 적재 여부 → 기간 → 중복(SISMEMBER) → 재고(GET) → DECR + SADD
   - 반환: SUCCESS / DUPLICATE(→409 ALREADY_ISSUED) / SOLD_OUT(→409) / NOT_IN_PERIOD(→400) / NOT_READY(→DB로 사유 구분: 404 또는 503 STOCK_NOT_READY)
2. SUCCESS일 때만 DB 트랜잭션(TransactionTemplate, Redis 호출 뒤에 짧게): coupon_issues INSERT → 조건부 UPDATE(issued_quantity +1)
3. DB가 실패하면 `coupon-issue-restore.lua`(INCR + SREM)로 보상. 유니크 위반이면 SREM은 안 함(DB에 이력이 있으므로).
- 재고 적재: 쿠폰 생성의 afterCommit에서 `coupon-stock-load.lua`(이벤트 오픈 전 미리). 롤백된 쿠폰이 Redis에 남지 않게 커밋 이후.
- 복구: POST /api/admin/coupons/{id}/stock/sync — DB 발급 이력 기준 재적재 (트래픽 없을 때만, 진행 중이면 커밋 전 발급이 사라짐).
- 규칙: 판정은 반드시 Lua 하나로 (GET 후 DECR 분리 금지 — check-then-act). 스크립트에는 O(1) 명령만.
  Lua 스크립트는 기동 시 문자열로 읽어 DefaultRedisScript(String, Class)로 만든다
  (ResourceScriptSource 금지: 호출마다 동기화된 파일 변경 확인 → 모든 요청 직렬화. 실측 10k회 12.1s → 2.9s).
- Redis 장애 시 DB 방식으로 자동 전환하지 않는다 (전환 순간 두 재고가 갈라짐). 발급 중단 + 복구 후 sync.

**키 구조** (중괄호는 Redis Cluster hash tag — 세 키를 같은 슬롯에 둬야 Lua 하나에서 다룰 수 있음, 만료 = 발급 종료 + 7일)

| 키 | 타입 | 내용 |
|---|---|---|
| `event:{couponId}:stock` | string | 남은 재고 |
| `event:{couponId}:issued` | set | 발급받은 userId (첫 SADD 때 생성, 스크립트가 재고 키와 같은 TTL 부여) |
| `event:{couponId}:meta` | hash | `start`, `end` (epoch ms) — 발급 경로에서 DB를 읽지 않기 위해 추가 |
| `event:{couponId}:restored` | set | 보상(복구)한 requestId — 이중 복구 방지 + 취소된 요청 판별 (6장). 재적재해도 유지 |
| `issue-request:{requestId}` | hash | 비동기 PENDING (couponId, userId, requestedAt), TTL 1일 (5장) |

**3방식 성능 비교** (재고 100, 32스레드, 로컬 Windows + Docker Desktop, 같은 실행에서 측정, 모든 실행 초과·중복 발급 0)

| 방식 | 1,000명 | 10,000명 | 1,000명 × 3회 | 최대 경합 (재고 1000 / 1000명) |
|---|---:|---:|---:|---:|
| 비관적 락 | 5,280 ms | 26,577 ms | 9,021 ms | 5,896 ms |
| 낙관적 락 | 4,428 ms | 19,132 ms | 6,346 ms | 19,232 ms (충돌 5,360회) |
| **Redis** | **684 ms** | **2,387 ms** | **644 ms** | **3,234 ms** |
| (참고) 조건부 UPDATE | 2,563 ms | 16,866 ms | 4,906 ms | 6,217 ms |

- 요청이 재고보다 많을수록 Redis가 유리 (실패 요청이 DB에 안 감). 10,000명에서 비관적 대비 약 11배, 낙관적 대비 약 8배.
- 최대 경합(전원 성공)에서는 약 2배 — 성공 요청의 **동기 DB 쓰기**가 남은 병목 → 5단계에서 비동기화.

**정합성 이슈와 해결**
- 불변식: `Redis 남은 재고 + DB 발급 행 = 총 수량`, `Redis issued Set = DB 발급 userId 집합`.
  새 기능을 넣을 때 이 두 식이 깨지지 않는지 테스트로 확인한다 (RedisCompensationConcurrencyTest).

| 이슈 | 결과 | 현재 해결 |
|---|---|---|
| Redis 성공 후 DB 저장 실패 | 재고 -1, 발급 없음 | 보상 Lua(INCR + SREM), 원자적. 정상 300 + 실패 700 동시에서도 불변식 유지 검증 |
| 보상 중 "거짓 소진" | 실패 요청이 재고를 잠깐 쥐는 동안 다른 사람이 SOLD_OUT | 데이터는 맞음. DB 실패가 드물면 허용 (완화: 남은 재고 있으면 1회 재시도) |
| Redis Set 유실 후 같은 사람 재요청 | DB 유니크 위반 | 재고만 되돌리고 Set 유지, ALREADY_ISSUED |
| Redis와 DB 카운터 불일치 | 조건부 UPDATE 0행 | 예외 → 롤백(INSERT 포함) + 보상 (DB 제약이 이중 안전망) |
| 보상 실패 (Redis 순간 장애) | 덜 발급(안전한 방향) | 에러 로그 + sync API |
| Redis 데이터 유실 / 미적재 | NOT_READY → 503 | sync API로 DB 기준 재적재 |
| **Lua 성공 직후 서버 종료** (보상 불가) | 유령 발급: 재고 -1, Set에 있지만 DB 없음 | **미구현**. 선택지: 대조 배치(ZSET 시각 필요) / pending + 워커 / Lua 안 XADD(Stream) / Kafka+아웃박스 / 사후 대조. 5단계 설계 시 C(Stream) vs B+D(pending+Kafka) 결정 |
| DB 타임아웃 후 보상(실제로는 커밋됨) | 재고가 하나 더 풀림 | DB CHECK·조건부 UPDATE가 초과 발급을 최종 차단 |

## Kafka 비동기 발급 (5단계, 기본 모드) — 상세: docs/concurrency-notes.md 5~7장
코드: coupon/issue/async/ (AsyncCouponIssueRequester, CouponIssueEventConsumer, CouponIssueEventProcessor, CouponIssueKafkaConfig,
CouponIssueConsumerProperties, CouponIssueConsumerMetrics), coupon/request/ (IssueRequest, PendingIssueRequestStore, 조회 API),
coupon/reconcile/ (대조 점검), V4(issue_requests)

**모드 전환**: app.coupon.issue.mode (COUPON_ISSUE_MODE) = async(기본, 202) | sync(201, strategy 사용, 4단계까지의 방식).
CouponIssueService.request()가 분기하고, 결과는 IssueResult(Issued / Accepted) sealed 타입 → 컨트롤러가 201 / 202로 매핑.

**토픽 구조**

| 토픽 | 파티션 | 키 | 값 | 컨슈머 그룹 |
|---|---|---|---|---|
| `coupon-issue-requests` | app.kafka.topic.partitions (기본 3) | eventId(쿠폰 ID) | JSON `CouponIssueRequestedEvent(requestId, eventId, userId, requestedAt)` | `coupon-issue-consumer` (리스너 id `couponIssueListener`, concurrency 기본 3) |
| `coupon-issue-requests.DLT` | 메인과 같은 수 (원본 파티션 번호로 보냄) | 원본 그대로 | 원본 + 예외 헤더(`kafka_dlt-exception-*`) | `coupon-issue-dlt-consumer` (전용 컨테이너, 2초 간격 무한 재시도) |

- replicas = app.kafka.replicas (로컬 1, 운영 3 + min.insync.replicas=2). 파티션은 늘리기만 가능.
- Producer: acks=all, enable.idempotence=true, max.in.flight ≤ 5, delivery.timeout 10s. 값은 ObjectMapper + StringSerializer(JSON 문자열).

**파티션 키 = eventId(쿠폰 ID)**
- 같은 쿠폰은 항상 같은 파티션 → 한 컨슈머 스레드가 순서대로 처리 → `coupons` 행 락 경합이 없다 (3~4단계의 병목 제거).
- 대가: 이벤트 하나는 한 파티션·한 스레드에 몰림 → 파티션·스레드를 늘려도 **이벤트 하나는 빨라지지 않는다** (측정으로 확인).
  여러 이벤트가 동시에 열리면 늘린 만큼 병렬. 파티션은 "동시에 열리는 이벤트 수"보다 넉넉히 (해시 충돌로 몰림).
- userId 키는 부하는 고르지만 같은 쿠폰의 쓰기가 흩어져 행 락 경합이 돌아오고, 쿠폰별 순서도 사라져서 채택하지 않음.

**202 흐름 (요청 경로에 DB 접근 없음)**
1. Lua 판정 (4단계와 동일). 실패면 409 / 400 / 503을 바로 응답하고 Kafka에는 보내지 않는다.
2. PENDING 기록 `issue-request:{requestId}` (TTL 1일, **발행 전에** — 컨슈머가 먼저 끝나도 순서가 뒤집히지 않게)
3. Kafka 발행 후 **브로커 ack(acks=all)를 최대 5초 대기**
4. 202 + `Location: /api/issue-requests/{requestId}`. 202 = "판정은 끝, DB 저장은 처리 중"(201은 리소스가 생겼다는 뜻이라 부적절)
5. 발행 실패 / 타임아웃 → 보상(restoreId = requestId) + PENDING 삭제 + 503 COUPON_ISSUE_UNAVAILABLE
- 상태 조회 GET /api/issue-requests/{id}: DB(COMPLETED/FAILED) → Redis(PENDING) → 404. 본인 것만 (남의 requestId는 존재 여부도 숨김).
- issue_requests에는 최종 결과만 저장 (PENDING은 DB에 안 씀). user_id FK 없음 (회원 FK 위반 실패도 FAILED로 남기려고).

**컨슈머: 멱등 / 재시도 / DLT / 커밋** (ack-mode=record, enable-auto-commit=false)
- 처리 순서: ① 멱등 1차 — issue_requests에 requestId가 있으면 건너뜀 → ② 취소 확인 — isRestored(couponId, requestId)면 발급하지 않고
  FAILED(PUBLISH_CANCELLED), 보상 안 함 → ③ 한 트랜잭션: coupon_issues INSERT → issued_quantity +1(기간 검사는 event.requestedAt 기준)
  → issue_requests COMPLETED
- 멱등 2차: 동시 처리로 ①을 함께 통과하면 coupon_issues 유니크 / issue_requests PK 위반 → 같은 requestId 결과가 있으면
  "중복"으로 정상 종료 (FAILED·보상 금지). 없으면 다른 요청의 발급 → FAILED(COUPON_ALREADY_ISSUED)
- 영구 실패(FK, DB 중복, 재고 불일치): **FAILED 먼저 기록 → 그다음 Redis 보상** (반대 순서면 재처리 시 초과 발급 위험)
- 일시 실패: 지수 백오프(app.kafka.consumer.retry: 3회, 0.5s ×2, 상한 5s). 재시도 중엔 같은 파티션도 대기(쿠폰별 순서 유지).
  소진 → DLT 발행. 역직렬화 실패(InvalidCouponIssueMessageException)는 재시도 없이 바로 DLT.
- DLT 컨슈머: 결과가 이미 있으면 건너뜀, 없으면 FAILED(RETRY_EXHAUSTED) → 보상 → PENDING 삭제. DB가 죽어 있으면 복구될 때까지 재시도.
- 오프셋: 리스너가 정상 반환한 뒤에만 커밋 = DB 커밋 성공 후. 예외면 커밋 없이 되감아 재시도, DLT 발행에 성공해야 오프셋을 넘김. 처리 전 커밋 금지.
- 메인 CommonErrorHandler Bean은 하나여야 Boot가 기본 컨테이너에 자동 적용한다 (DLT용 핸들러는 Bean으로 만들지 않음).
- 지표 CouponIssueConsumerMetrics: failedDeliveries(실패한 시도, 최초 포함: 재시도 3회면 4), dltPublished, duplicatesSkipped.
  Spring Kafka RetryListener.failedDelivery는 "실패할 때마다" 호출된다 (재시도 횟수 아님).
- FAILED 사유: DATA_INTEGRITY_VIOLATION / COUPON_ALREADY_ISSUED / STOCK_MISMATCH / RETRY_EXHAUSTED / PUBLISH_CANCELLED

**보상 로직 (멱등)**
- RedisCouponStock.restore(couponId, userId, removeUser, restoreId). Lua가 `event:{id}:restored`에 restoreId를 먼저 SADD하고, 처음일 때만 INCR + SREM.
  비동기는 restoreId = requestId → 발행 실패 / 컨슈머 실패 / DLT 어느 경로든 같은 요청은 **한 번만** 복구. 동기 경로는 "sync-" + UUID.
- removeUser=false는 DB에 이미 이력이 있는 경우(유니크 위반) — 재고만 되돌리고 Set에는 남김.
- restored는 재적재(load)해도 지우지 않는다 (Kafka에 남은 취소 요청 메시지 대비).
- 보상 실패는 "덜 발급"되는 방향(안전) → 로그 + 대조 점검으로 감지.

**대조 점검**: CouponStockReconciler — 불변식(남은 재고 + DB 발급 = 총 수량, Set = DB 사용자, 카운터 = 행) 위반만 WARN 로그, 수정하지 않음.
GET /api/admin/coupons/{id}/reconciliation, 스케줄러(app.coupon.reconcile.*, 10분, 종료 후 1분~7일 이벤트). 테스트에서는 꺼 둔다.

**남은 한계** (docs 6-4, 초과 발급은 어떤 경우에도 DB 제약이 최종 차단)

| 상황 | 결과 | 지금 |
|---|---|---|
| Lua 성공 직후, 발행 전에 서버 종료 | 유령 발급 (재고 -1, Set에 있음, DB·Kafka 없음) | 감지만 (대조 점검 "Redis에만 있는 사용자"). 근본 해결은 Lua 안 XADD / PENDING 워커 |
| 발행 타임아웃인데 실제로는 기록 + 컨슈머가 보상보다 먼저 처리 | 503인데 쿠폰 있음, Redis 재고 1 과다 | 감지만 ("DB에만 있는 사용자") |
| 보상 Lua 실패 | 덜 발급 | 로그 + 대조 점검 |
| 이벤트 하나의 DB 반영 속도 | 파티션당 약 50건/s (건당 처리) | 배치 컨슈머로 개선 예정 |
| 스케줄러를 여러 서버에서 실행 | 중복 실행(읽기 전용) | ShedLock으로 한 대만 (8-5, 2026-11-27) |

**측정 결과** (AsyncIssueBenchmarkTest, 32스레드, Testcontainers, 로컬 Windows + Docker Desktop, 워밍업 1회 후 1회 측정, 정합성 매회 확인)

| 시나리오 | 방식 | 응답 p50 / p99 | 모든 응답 반환 | DB 반영 완료 |
|---|---|---|---:|---:|
| 재고 100 / 1,000명 | 동기 Redis | 5 / 195 ms | 527 ms | 527 ms |
| | Kafka 비동기 | 4 / 38 ms | 209 ms | 1,961 ms |
| 재고 100 / 10,000명 | 동기 Redis | 3 / 25 ms | 1,494 ms | 1,494 ms |
| | Kafka 비동기 | 4 / 18 ms | 1,494 ms | 2,292 ms |
| 재고 1,000 / 1,000명 | 동기 Redis | 72 / 178 ms | 2,508 ms | 2,508 ms |
| | Kafka 비동기 | **19 / 27 ms** | **620 ms** | 12,023 ms |

| 파티션 / 스레드 | 이벤트 1개 (1,000건) | 이벤트 6개 동시 (1,200건) |
|---|---:|---:|
| 3 / 1 | 20.0 s | 26.3 s |
| 3 / 3 | 14.6 s | 14.3 s |
| 6 / 6 | 16.2 s | **7.3 s** |

- 비동기는 사용자 응답(특히 p95 이상 꼬리)을 크게 줄이지만, DB 반영 완료는 건당 처리 때문에 동기보다 느리다.
- 파티션·스레드는 이벤트가 여러 개일 때만 효과가 있다. 완료 시간은 메시지가 가장 많이 몰린 파티션이 결정한다.

**테스트 메모**: DB 장애는 `ALTER TABLE issue_requests RENAME TO issue_requests_broken`으로 흉내 낸다
(CouponIssueConsumerReliabilityTest, @AfterEach에서 항상 복구). 커밋 오프셋은 AdminClient.listConsumerGroupOffsets로 확인.
