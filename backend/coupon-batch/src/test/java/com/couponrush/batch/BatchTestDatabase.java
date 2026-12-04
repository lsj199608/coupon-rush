package com.couponrush.batch;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 배치 테스트용 Postgres — 운영과 같은 순서로 준비한다:
 * ① coupon-api 의 마이그레이션(V1~)을 슈퍼유저로 적용 (업무 표·통계 표·coupon_batch 권한·batch 스키마)
 * ② coupon_batch 에 비밀번호 (운영에서는 infra/postgres/30-coupon-batch-db.sh)
 * ③ 앱은 coupon_batch 로 접속 → 자기 Flyway 가 batch 스키마에 BATCH_* 표를 만든다
 * coupon-api 마이그레이션을 그대로 쓰므로, 스키마가 바뀌어 배치 SQL 이 깨지면 이 테스트가 먼저 알려 준다.
 */
public final class BatchTestDatabase {

    public static final String BATCH_USER = "coupon_batch";
    public static final String BATCH_PASSWORD = "test-batch-password";
    /** 테스트 작업 폴더 = 모듈 폴더(backend/coupon-batch) */
    private static final String COUPON_API_MIGRATIONS = "filesystem:../coupon-api/src/main/resources/db/migration";

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));

    private static JdbcTemplate admin;

    private BatchTestDatabase() {
    }

    public static synchronized void start() {
        if (admin != null) {
            return;
        }
        POSTGRES.start();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(COUPON_API_MIGRATIONS)
                .load()
                .migrate();
        JdbcTemplate superuser = new JdbcTemplate(
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        superuser.execute("ALTER ROLE " + BATCH_USER + " LOGIN PASSWORD '" + BATCH_PASSWORD + "'");
        admin = superuser;
    }

    public static String jdbcUrl() {
        start();
        return POSTGRES.getJdbcUrl();
    }

    /** 테스트 데이터 준비·정리용 (= coupon-api 계정, 슈퍼유저). 배치 계정은 원본 표에 못 쓴다 */
    public static JdbcTemplate admin() {
        start();
        return admin;
    }
}
