-- 9단계: 끝난 이벤트의 결과 집계 (coupon-batch 가 쓴다, coupon-api 는 관리자 화면에서 읽는다)
-- 원본(coupons, coupon_issues, issue_requests)에서 계산한 "파생 데이터"라 언제든 다시 만들 수 있다.
-- 다시 집계 = 그 이벤트의 세 표 행을 지우고 새로 넣기 (한 트랜잭션) → 몇 번 돌려도 같은 결과.
-- 기본 키가 이벤트(+ 분 / 사유)라서 같은 결과가 두 번 들어가는 일을 DB 가 막는다.
-- ON DELETE CASCADE: 파생 데이터라 원본 이벤트가 사라지면 함께 사라져도 된다 (운영에서 이벤트를 지우지는 않음)

-- 이벤트 하나의 요약 (이벤트당 1행)
CREATE TABLE coupon_stats
(
    coupon_id               BIGINT                      PRIMARY KEY REFERENCES coupons (id) ON DELETE CASCADE,
    total_quantity          INTEGER                     NOT NULL,   -- 집계 당시 값 복사 (그래프가 coupons 를 다시 읽지 않게)
    issued_count            INTEGER                     NOT NULL,   -- coupon_issues 행 수
    completed_request_count INTEGER                     NOT NULL,   -- issue_requests COMPLETED (sync 모드 발급은 0)
    failed_request_count    INTEGER                     NOT NULL,   -- issue_requests FAILED (DB 저장 단계 실패만 — Redis 거절은 기록이 없다)
    first_issued_at         TIMESTAMP(6) WITH TIME ZONE,            -- NULL = 발급 0건
    last_issued_at          TIMESTAMP(6) WITH TIME ZONE,
    sold_out_at             TIMESTAMP(6) WITH TIME ZONE,            -- total_quantity 번째 발급 시각, 다 안 나갔으면 NULL
    sold_out_millis         BIGINT,                                 -- sold_out_at - issue_start_at
    job_execution_id        BIGINT                      NOT NULL,   -- 만든 배치 실행 (batch 스키마, 주인이 달라 FK 없음)
    aggregated_at           TIMESTAMP(6) WITH TIME ZONE NOT NULL,

    CONSTRAINT ck_coupon_stats_counts CHECK (
        total_quantity > 0
            AND issued_count BETWEEN 0 AND total_quantity
            AND completed_request_count >= 0
            AND failed_request_count >= 0),
    -- 발급이 있으면 첫·마지막 시각이 모두 있고, 없으면 모두 없다
    CONSTRAINT ck_coupon_stats_issued_at CHECK (
        (issued_count = 0 AND first_issued_at IS NULL AND last_issued_at IS NULL)
            OR (issued_count > 0 AND first_issued_at IS NOT NULL AND last_issued_at IS NOT NULL
                AND first_issued_at <= last_issued_at)),
    -- 매진 = 다 나갔을 때만, 매진 시각과 걸린 시간은 함께 있거나 함께 없다
    CONSTRAINT ck_coupon_stats_sold_out CHECK (
        (sold_out_at IS NULL AND sold_out_millis IS NULL AND issued_count < total_quantity)
            OR (sold_out_at IS NOT NULL AND sold_out_millis >= 0 AND issued_count = total_quantity))
);

-- 분 단위 발급 추이 (발급이 있던 분만 — 빈 분은 화면에서 0으로 채운다)
CREATE TABLE coupon_stats_minutes
(
    coupon_id        BIGINT                      NOT NULL REFERENCES coupons (id) ON DELETE CASCADE,
    minute_at        TIMESTAMP(6) WITH TIME ZONE NOT NULL,   -- date_trunc('minute', issued_at)
    issued_count     INTEGER                     NOT NULL,   -- 그 1분 동안
    cumulative_count INTEGER                     NOT NULL,   -- 그 분까지 누적

    CONSTRAINT pk_coupon_stats_minutes PRIMARY KEY (coupon_id, minute_at),
    CONSTRAINT ck_coupon_stats_minutes_counts CHECK (issued_count > 0 AND cumulative_count >= issued_count)
);

-- 실패 사유별 건수 (issue_requests FAILED 의 failure_reason. 사유가 늘어도 컬럼을 추가하지 않게 행으로)
-- failure_reason 값 목록 CHECK 는 두지 않는다 — 원본 issue_requests.failure_reason 에도 없고, 원본에 있는 값을 그대로 옮기는 표라서
CREATE TABLE coupon_stats_failures
(
    coupon_id      BIGINT      NOT NULL REFERENCES coupons (id) ON DELETE CASCADE,
    failure_reason VARCHAR(50) NOT NULL,   -- issue_requests.failure_reason 과 같은 길이
    request_count  INTEGER     NOT NULL,

    CONSTRAINT pk_coupon_stats_failures PRIMARY KEY (coupon_id, failure_reason),
    CONSTRAINT ck_coupon_stats_failures_count CHECK (request_count > 0)
);
