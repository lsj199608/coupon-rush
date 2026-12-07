# 결과 집계 배치 (9단계, coupon-batch)

통계 화면은 [frontend.md](frontend.md)의 "결과 통계".

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## Spring Batch 계획 (E, 2026-11-22 결정)
- **기능: 종료된 이벤트 결과 집계** — 끝난 이벤트마다 발급 이력을 읽어 통계 테이블에 저장
  (총 발급 수, 오픈 → 소진까지 걸린 시간, 분 단위 발급 추이, 실패 사유별 건수). 관리자 화면 그래프로 표시(선택).
  배울 것: chunk(묶음 읽기·쓰기), JobParameters(날짜)로 중복 실행 방지, 실패 지점부터 재시작, 다시 돌려도 같은 결과(멱등), 실행 이력.
  대조 점검(Redis ↔ DB)을 첫 Step으로 넣을지는 세부 설계 때 (넣으면 Redis 키 구조를 몰라도 되게 coupon-api 대조 API 호출 고려).
- **위치: 별도 모듈 coupon-batch** (현업에서 더 흔한 구조 — api / batch 분리 배포). 이유: 오픈 순간 발급 서버 자원을 나눠 쓰지 않음,
  API 서버가 여러 대여도 배치는 한 번만, 따로 배포, "실행 → Job → 종료" 프로세스로 실행 이력·재시작이 깔끔.
- **DB는 coupon-api와 같은 coupon_rush (현업 표준 — 같은 도메인의 API·배치는 DB 공유)**. 배치는 그 서비스 데이터를 읽어 가공하는 일이라
  DB를 나누면 쿠폰 데이터를 다시 복사해야 한다. DB를 따로 두는 건 규모가 커진 뒤의 선택(읽기 전용 복제본에서 읽기, 분석용 DB·웨어하우스 적재).
  대신 같은 DB 안에서 **스키마와 계정으로 영역·권한을 나눈다**:
  ```
  PostgreSQL 서버 하나
  ├─ 데이터베이스 coupon_rush
  │   ├─ 스키마 public ← 주인 coupon-api (업무 테이블 + 통계 테이블, coupon-api Flyway)
  │   │      coupon-batch: 발급 관련 테이블 읽기만, 통계 테이블 쓰기
  │   └─ 스키마 batch  ← 주인 coupon-batch (Spring Batch BATCH_* 실행 이력, coupon-batch 자기 Flyway·별도 이력 테이블)
  └─ 데이터베이스 web_chat ← 주인 web-chat-service (D6)
  ```
  - 통계 테이블은 public / coupon-api 소유: 관리자 화면에서 coupon-api가 보여 줄 데이터라서. 배치는 쓰기만.
  - BATCH_* 는 batch 스키마 / coupon-batch 소유: 쿠폰 업무와 무관한 프레임워크 기록이라 업무 테이블과 섞지 않는다
    (Flyway 두 개가 같은 DB를 다루되 스키마·이력 테이블이 달라 충돌하지 않음. spring.batch.jdbc.table-prefix = batch.BATCH_).
  - **배치 전용 DB 계정 coupon_batch**: public 발급 관련 테이블 SELECT만, 통계 테이블 INSERT/UPDATE/DELETE, batch 스키마 전부.
    배치 버그가 발급 데이터를 바꾸는 사고를 문서 규칙이 아니라 DB 권한으로 막는다. 계정·권한은 Postgres 초기화 스크립트 + 기존 볼륨용 수동 절차,
    새 env(배치 계정 비밀번호) → infra/.env.example·README 환경변수 표 갱신.
  - 엔티티 공유 없이 SQL(JdbcCursorItemReader 등)로 접근. llm-service·mcp-server·web-chat-service는 여전히 coupon_rush 에 접근하지 않는다.
  - E 시작 때 공통 메모(현재 CLAUDE.md 2. 구조의 데이터 주인)의 DB 규칙을 이 내용으로 바꾼다 ("coupon_rush 의 주인은 쿠폰 도메인 = coupon-api + coupon-batch, 영역은 스키마·계정으로").
  - 비교: **같은 서비스(쿠폰 API·배치)는 DB 공유 + 스키마·권한 구분 / 다른 서비스(채팅, D6)는 데이터베이스 자체를 분리.**
- 같은 DB를 쓰는 위험과 대비: 스키마 변경에 깨짐(배치 테스트도 coupon-api 마이그레이션을 적용한 DB에서) / 발급 성능 방해(한가한 시간 실행, 작은 chunk·커넥션 풀) /
  쓰기 충돌(발급 테이블은 계정 권한으로 쓰기 불가) / 규칙 중복(집계에 필요한 규칙만 SQL, 많아지면 coupon-domain 모듈 분리).

## 결과 집계 배치 (9단계) — backend/coupon-batch, com.couponrush.batch
```
bootRun / CronJob ─▶ CouponResultJobRunner (targetDate = 인자 또는 어제 KST, --rerun 이면 식별 파라미터 rerunAt 추가)
  └▶ couponResultJob ─ couponResultStep (chunk app.batch.chunk-size 10)
       리더 endedCouponReader  : coupons WHERE issue_end_at ∈ [그날 0시, 다음 날 0시) KST, id 순 페이지 (재시작 때 마지막 id 다음부터)
       프로세서 CouponResultCalculator : coupon_issues(수·첫/마지막·매진 = total번째 issued_at·분별) + issue_requests(COMPLETED·FAILED 사유별)
       라이터 CouponResultWriter : 이벤트마다 통계 3표 DELETE → INSERT (chunk 한 트랜잭션)
  종료 코드: 0 = COMPLETED 또는 이미 성공한 날짜(JobInstanceAlreadyCompleteException), 1 = 그 밖
```
- 접속: coupon_rush + 계정 coupon_batch(COUPON_BATCH_DB_PASSWORD). coupon-api 계정은 받지 않는다. 웹 서버 없음(web-application-type none).
- **표 위치**: Spring Batch 표는 spring.batch.jdbc.table-prefix=batch.BATCH_, initialize-schema never(Flyway로만). 자기 Flyway는 schemas/default-schema batch,
  create-schemas false(스키마는 coupon-api V12가 만듦 → coupon-api를 한 번도 안 띄운 DB면 여기서 멈춤), 이력 표 batch.flyway_schema_history.
  V1 = spring-batch-core 5.2.6 jar의 schema-postgresql.sql 그대로 — **Spring Batch 버전을 올리면 migration SQL을 새 버전으로 추가**.
- Boot 기본 실행기(spring.batch.job.enabled)는 끔: "인자 없으면 어제"와 --rerun, 이미 성공한 날짜를 실패로 보지 않기 위해 직접 실행기.
- 시각 기준 coupon_issues.issued_at(비동기도 Redis 판정 시각). 발급 카운터 ≠ 이력 수면 WARN(통계는 이력 기준). 사유 없는 FAILED는 UNKNOWN.
- 페이지 리더를 고른 이유: 커서 리더는 Step 내내 커서·연결을 쥔다. 페이지는 페이지마다 새 쿼리, 정렬 키(id)로 재시작 위치를 남긴다.
- 테스트: BatchTestDatabase — 컨테이너에 **coupon-api 마이그레이션 폴더를 직접 적용**(filesystem:../coupon-api/...) 후 coupon_batch 비밀번호 →
  앱은 coupon_batch로 접속(DynamicPropertyRegistrar). 스키마가 바뀌어 배치 SQL이 깨지면 여기서 먼저 잡힌다. 데이터 준비·정리는 슈퍼유저(admin()).
  @BatchIntegrationTest(run-on-startup false + @SpringBatchTest), 정리는 JobRepositoryTestUtils.removeJobExecutions().
- 새 모듈이라 네 Dockerfile에 coupon-batch/build.gradle COPY 추가(규칙) — 이제 다섯 Dockerfile이 서로의 build.gradle을 모두 COPY한다.
- **배포 (E5)**: CronJob coupon-batch(base/coupon-batch.yaml). timeZone 없으면 노드 시간대(UTC)라 03:00 UTC = 한국 정오에 돈다 → Asia/Seoul 명시.
  concurrencyPolicy Forbid, startingDeadlineSeconds 3600(1시간 넘게 놓치면 건너뜀 → 그날은 손으로 --targetDate), backoffLimit 1(재시도 = 같은 날짜 → Spring Batch가 이어서),
  restartPolicy Never(실패 Pod가 기록으로 남음), 성공·실패 이력 3개씩. 손으로: `kubectl create job --from=cronjob/coupon-batch coupon-batch-manual-1 -n coupon-rush`.
  날짜를 지정하려면 `--dry-run=client -o yaml`로 뽑아 containers[0].args에 `--targetDate=…` 추가 후 apply. Windows Git Bash에서 kubectl exec에 컨테이너 경로를 넘길 땐 MSYS_NO_PATHCONV=1.
