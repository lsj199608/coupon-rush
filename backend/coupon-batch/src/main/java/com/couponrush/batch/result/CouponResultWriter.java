package com.couponrush.batch.result;

import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.ItemWriter;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;

/**
 * 라이터: 이벤트마다 통계 표 3개의 기존 행을 지우고 새로 넣는다 → 몇 번 돌려도 같은 결과 (멱등).
 * 묶음(chunk) 하나가 한 트랜잭션이라 중간에 실패하면 그 묶음 전체가 롤백 — 반쪽 결과(요약만 있고 추이 없음)가 남지 않는다.
 * 배치 계정은 이 세 표에만 쓸 수 있다 (coupon-api Flyway V12).
 */
public class CouponResultWriter implements ItemWriter<CouponResult> {

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final long jobExecutionId;

    public CouponResultWriter(JdbcTemplate jdbcTemplate, Clock clock, long jobExecutionId) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
        this.jobExecutionId = jobExecutionId;
    }

    @Override
    public void write(Chunk<? extends CouponResult> chunk) {
        Timestamp aggregatedAt = ts(clock.instant());
        for (CouponResult result : chunk) {
            long id = result.couponId();
            jdbcTemplate.update("DELETE FROM coupon_stats_minutes WHERE coupon_id = ?", id);
            jdbcTemplate.update("DELETE FROM coupon_stats_failures WHERE coupon_id = ?", id);
            jdbcTemplate.update("DELETE FROM coupon_stats WHERE coupon_id = ?", id);

            jdbcTemplate.update("""
                    INSERT INTO coupon_stats (coupon_id, total_quantity, issued_count, completed_request_count,
                                              failed_request_count, first_issued_at, last_issued_at, sold_out_at,
                                              sold_out_millis, job_execution_id, aggregated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, result.totalQuantity(), result.issuedCount(), result.completedRequestCount(),
                    result.failedRequestCount(), ts(result.firstIssuedAt()), ts(result.lastIssuedAt()),
                    ts(result.soldOutAt()), result.soldOutMillis(), jobExecutionId, aggregatedAt);

            jdbcTemplate.batchUpdate("INSERT INTO coupon_stats_minutes VALUES (?, ?, ?, ?)", result.minutes(), 500,
                    (ps, m) -> {
                        ps.setLong(1, id);
                        ps.setTimestamp(2, ts(m.minuteAt()));
                        ps.setInt(3, m.issuedCount());
                        ps.setInt(4, m.cumulativeCount());
                    });
            jdbcTemplate.batchUpdate("INSERT INTO coupon_stats_failures VALUES (?, ?, ?)", result.failures(), 100,
                    (ps, f) -> {
                        ps.setLong(1, id);
                        ps.setString(2, f.reason());
                        ps.setInt(3, f.requestCount());
                    });
        }
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
