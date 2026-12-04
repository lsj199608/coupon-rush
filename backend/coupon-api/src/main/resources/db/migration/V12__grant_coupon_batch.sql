-- 9단계: 배치 전용 계정 coupon_batch 의 권한 (coupon-batch 모듈이 이 계정으로 접속한다)
--
-- 왜 권한을 여기(coupon-api Flyway)서 주나:
--   통계 표는 V11 이 만든다 → Postgres 초기화 스크립트(DB를 처음 만들 때)가 도는 시점에는 표가 아직 없어 GRANT 할 수 없다.
--   표를 만드는 쪽이 같은 자리에서 권한까지 정하면 순서 문제가 없고, "어느 표를 배치가 읽고 쓰나"가 표 정의 옆에 남는다.
-- 비밀번호는 여기 넣지 않는다 (git 에 올라감). 계정을 LOGIN 으로 바꾸고 비밀번호를 정하는 일은
--   infra/postgres/30-coupon-batch-db.sh 가 .env 의 COUPON_BATCH_DB_PASSWORD 로 한다.
--   어느 쪽이 먼저 돌아도 된다: 여기서는 계정이 없을 때만 NOLOGIN 으로 만들고, 스크립트는 있으면 LOGIN + 비밀번호만 바꾼다.
--
-- ⚠ 배치가 새 표를 읽어야 하면 그 표를 만드는 마이그레이션에 GRANT 도 함께 넣는다 (기본 권한으로 모든 새 표를 열지 않는다 —
--   ALTER DEFAULT PRIVILEGES 를 쓰면 users·llm_requests 처럼 배치와 무관한 표까지 읽게 된다).

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'coupon_batch') THEN
        CREATE ROLE coupon_batch NOLOGIN;
    END IF;
    -- web_chat 초기화 스크립트(D6)가 이 데이터베이스의 PUBLIC CONNECT 를 거뒀다 → 따로 준다. DB 이름은 환경마다 달라 동적으로
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO coupon_batch', current_database());
END
$$;

-- Spring Batch 실행 이력(BATCH_*) 자리. 주인이 coupon_batch 라 그 안의 표는 coupon-batch 의 Flyway 가 만든다
CREATE SCHEMA IF NOT EXISTS batch AUTHORIZATION coupon_batch;

-- public: 표를 만들 수는 없고(PG15+ 기본), 아래에 적은 표만 다룬다
GRANT USAGE ON SCHEMA public TO coupon_batch;

-- 원본(발급 데이터): 읽기만 — 배치 버그가 발급 데이터를 바꾸는 사고를 DB 권한으로 막는다
GRANT SELECT ON coupons, coupon_issues, issue_requests TO coupon_batch;

-- 결과(통계): 다시 집계 = 지우고 새로 넣기
GRANT SELECT, INSERT, UPDATE, DELETE ON coupon_stats, coupon_stats_minutes, coupon_stats_failures TO coupon_batch;
