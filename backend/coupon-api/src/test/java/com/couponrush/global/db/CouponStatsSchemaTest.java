package com.couponrush.global.db;

import com.couponrush.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V11 통계 표 (9단계 배치가 쓴다). 배치 코드에 버그가 있어도 말이 안 되는 결과는 DB 가 거부하는지 확인한다.
 */
@IntegrationTest
class CouponStatsSchemaTest {

    private static final Instant START = Instant.parse("2026-12-03T01:00:00Z");

    @Autowired JdbcTemplate jdbcTemplate;

    private long couponId;

    @BeforeEach
    void setUp() {
        couponId = jdbcTemplate.queryForObject("""
                INSERT INTO coupons (name, total_quantity, issued_quantity, issue_start_at, issue_end_at,
                                     version, created_at, updated_at)
                VALUES ('통계 표 시험', 3, 3, ?, ?, 0, now(), now())
                RETURNING id
                """, Long.class, ts(START), ts(START.plusSeconds(3600)));
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM coupons WHERE id = ?", couponId);   // 통계 행은 CASCADE 로 함께
    }

    @Test
    void 매진된_이벤트의_요약_추이_실패사유를_저장한다() {
        insertStats(3, 3, ts(START.plusMillis(100)), ts(START.plusMillis(900)), ts(START.plusMillis(900)), 900L);
        jdbcTemplate.update("INSERT INTO coupon_stats_minutes VALUES (?, ?, 3, 3)", couponId, ts(START));
        jdbcTemplate.update("INSERT INTO coupon_stats_failures VALUES (?, 'RETRY_EXHAUSTED', 2)", couponId);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT sold_out_millis FROM coupon_stats WHERE coupon_id = ?", Long.class, couponId)).isEqualTo(900L);
    }

    @Test
    void 발급_0건이면_시각이_모두_비어_있어야_한다() {
        assertThatThrownBy(() -> insertStats(3, 0, ts(START), ts(START), null, null))
                .isInstanceOf(DataIntegrityViolationException.class);

        insertStats(3, 0, null, null, null, null);   // 정상
    }

    @Test
    void 발급_수가_총_수량을_넘으면_거부한다() {
        assertThatThrownBy(() -> insertStats(3, 4, ts(START), ts(START), ts(START), 0L))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 다_나가지_않았는데_매진_시각이_있으면_거부한다() {
        assertThatThrownBy(() -> insertStats(3, 2, ts(START), ts(START), ts(START), 0L))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 다_나갔는데_매진_시각이_없으면_거부한다() {
        assertThatThrownBy(() -> insertStats(3, 3, ts(START), ts(START), null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 첫_발급이_마지막_발급보다_늦으면_거부한다() {
        assertThatThrownBy(() -> insertStats(3, 2, ts(START.plusSeconds(1)), ts(START), null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 같은_이벤트의_요약은_한_행뿐이다() {
        insertStats(3, 0, null, null, null, null);

        assertThatThrownBy(() -> insertStats(3, 0, null, null, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 분_추이는_발급이_있는_분만_누적은_그_분_발급_수_이상이다() {
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO coupon_stats_minutes VALUES (?, ?, 0, 0)", couponId, ts(START)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO coupon_stats_minutes VALUES (?, ?, 2, 1)", couponId, ts(START)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 실패_사유_건수는_1_이상이다() {
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO coupon_stats_failures VALUES (?, 'RETRY_EXHAUSTED', 0)", couponId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 없는_이벤트의_통계는_거부한다() {
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO coupon_stats_failures VALUES (?, 'RETRY_EXHAUSTED', 1)", Long.MAX_VALUE))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 이벤트를_지우면_통계도_함께_지워진다() {
        insertStats(3, 3, ts(START), ts(START), ts(START), 0L);
        jdbcTemplate.update("INSERT INTO coupon_stats_minutes VALUES (?, ?, 3, 3)", couponId, ts(START));
        jdbcTemplate.update("INSERT INTO coupon_stats_failures VALUES (?, 'RETRY_EXHAUSTED', 1)", couponId);

        jdbcTemplate.update("DELETE FROM coupons WHERE id = ?", couponId);

        for (String table : new String[]{"coupon_stats", "coupon_stats_minutes", "coupon_stats_failures"}) {
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM " + table + " WHERE coupon_id = ?", Integer.class, couponId))
                    .as(table).isZero();
        }
    }

    private void insertStats(int total, int issued, Timestamp first, Timestamp last,
                             Timestamp soldOutAt, Long soldOutMillis) {
        jdbcTemplate.update("""
                INSERT INTO coupon_stats (coupon_id, total_quantity, issued_count, completed_request_count,
                                          failed_request_count, first_issued_at, last_issued_at, sold_out_at,
                                          sold_out_millis, job_execution_id, aggregated_at)
                VALUES (?, ?, ?, 0, 0, ?, ?, ?, ?, 1, now())
                """, couponId, total, issued, first, last, soldOutAt, soldOutMillis);
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
}
