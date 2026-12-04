package com.couponrush.global.db;

import com.couponrush.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * V12: 배치 계정 coupon_batch 는 발급 데이터를 읽기만, 통계 표만 쓰고, batch 스키마에만 표를 만든다.
 * 실제로 그 계정으로 접속해서 확인한다 (문서 규칙이 아니라 DB 권한이 막는지).
 */
@IntegrationTest
class CouponBatchGrantTest {

    /** Postgres "권한 없음" SQLSTATE */
    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    @Autowired JdbcTemplate admin;     // 테스트 컨테이너의 기본 계정 (= coupon-api 계정, 슈퍼유저)
    @Autowired DataSource dataSource;

    private JdbcTemplate batch;
    private long couponId;

    @BeforeEach
    void setUp() throws SQLException {
        // 운영에서는 30-coupon-batch-db.sh 가 하는 일 (V12 는 비밀번호 없는 NOLOGIN 계정만 만든다)
        admin.execute("ALTER ROLE coupon_batch LOGIN PASSWORD 'test-batch-password'");
        String url;
        try (Connection connection = dataSource.getConnection()) {
            url = connection.getMetaData().getURL();
        }
        batch = new JdbcTemplate(new DriverManagerDataSource(url, "coupon_batch", "test-batch-password"));

        couponId = admin.queryForObject("""
                INSERT INTO coupons (name, total_quantity, issued_quantity, issue_start_at, issue_end_at,
                                     version, created_at, updated_at)
                VALUES ('배치 권한 시험', 1, 0, now(), now() + interval '1 hour', 0, now(), now())
                RETURNING id
                """, Long.class);
    }

    @AfterEach
    void tearDown() {
        admin.update("DELETE FROM coupons WHERE id = ?", couponId);   // 통계 행은 CASCADE
        admin.execute("DROP TABLE IF EXISTS batch.grant_test");
    }

    @Test
    void 발급_데이터는_읽을_수_있다() {
        for (String table : List.of("coupons", "coupon_issues", "issue_requests")) {
            assertThatCode(() -> batch.queryForObject("SELECT count(*) FROM " + table, Long.class))
                    .as(table).doesNotThrowAnyException();
        }
    }

    @Test
    void 발급_데이터는_바꿀_수_없다() {
        assertDenied(() -> batch.update("UPDATE coupons SET issued_quantity = 1 WHERE id = ?", couponId));
        assertDenied(() -> batch.update("DELETE FROM coupon_issues"));
        assertDenied(() -> batch.update("DELETE FROM issue_requests"));
    }

    @Test
    void 배치와_무관한_표는_읽을_수도_없다() {
        for (String table : List.of("users", "llm_requests", "chatbot_turns", "shedlock")) {
            assertDenied(() -> batch.queryForObject("SELECT count(*) FROM " + table, Long.class));
        }
    }

    @Test
    void 통계_표는_넣고_고치고_지울_수_있다() {
        batch.update("""
                INSERT INTO coupon_stats (coupon_id, total_quantity, issued_count, completed_request_count,
                                          failed_request_count, job_execution_id, aggregated_at)
                VALUES (?, 1, 0, 0, 0, 1, now())
                """, couponId);
        batch.update("INSERT INTO coupon_stats_minutes VALUES (?, date_trunc('minute', now()), 1, 1)", couponId);
        batch.update("INSERT INTO coupon_stats_failures VALUES (?, 'RETRY_EXHAUSTED', 1)", couponId);
        batch.update("UPDATE coupon_stats SET failed_request_count = 1 WHERE coupon_id = ?", couponId);

        for (String table : List.of("coupon_stats", "coupon_stats_minutes", "coupon_stats_failures")) {
            assertThat(batch.update("DELETE FROM " + table + " WHERE coupon_id = ?", couponId)).as(table).isEqualTo(1);
        }
    }

    @Test
    void 표는_batch_스키마에만_만들_수_있다() {
        assertThatCode(() -> batch.execute("CREATE TABLE batch.grant_test (id BIGINT)")).doesNotThrowAnyException();
        assertDenied(() -> batch.execute("CREATE TABLE public.grant_test (id BIGINT)"));
    }

    private static void assertDenied(Runnable action) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).as("권한 없음이어야 한다").isNotNull();
        assertThat(sqlState(thrown)).isEqualTo(INSUFFICIENT_PRIVILEGE);
    }

    private static String sqlState(Throwable thrown) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t instanceof SQLException e) return e.getSQLState();
        }
        return null;
    }
}
