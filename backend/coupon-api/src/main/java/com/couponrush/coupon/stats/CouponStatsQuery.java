package com.couponrush.coupon.stats;

import com.couponrush.coupon.Coupon;
import com.couponrush.coupon.CouponRepository;
import com.couponrush.global.error.BusinessException;
import com.couponrush.global.error.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 통계 표 3개 읽기. 엔티티를 만들지 않고 SQL 로 읽는다 — 이 표들은 coupon-batch 가 쓰고 여기서는 보여 주기만 해서
 * JPA 로 관리할 상태가 없다 (ddl-auto validate 대상도 늘리지 않음).
 */
@Service
public class CouponStatsQuery {

    private final CouponRepository couponRepository;
    private final JdbcTemplate jdbcTemplate;

    public CouponStatsQuery(CouponRepository couponRepository, JdbcTemplate jdbcTemplate) {
        this.couponRepository = couponRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * REPEATABLE READ: 세 번의 SELECT 가 같은 스냅숏을 본다. 기본(READ COMMITTED)은 문장마다 새로 보므로
     * 배치가 그사이 다시 집계(지우고 넣기)를 커밋하면 요약은 옛 값·추이는 새 값처럼 섞일 수 있다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CouponStatsResponse get(Long couponId) {
        Coupon coupon = couponRepository.findById(couponId)
                .orElseThrow(() -> new BusinessException(ErrorCode.COUPON_NOT_FOUND));

        List<CouponStatsResponse.Summary> summaries = jdbcTemplate.query("""
                SELECT issued_count, completed_request_count, failed_request_count, first_issued_at, last_issued_at,
                       sold_out_at, sold_out_millis, aggregated_at
                FROM coupon_stats WHERE coupon_id = ?
                """, (rs, i) -> new CouponStatsResponse.Summary(
                rs.getInt("issued_count"),
                rs.getInt("completed_request_count"),
                rs.getInt("failed_request_count"),
                instant(rs, "first_issued_at"),
                instant(rs, "last_issued_at"),
                instant(rs, "sold_out_at"),
                rs.getObject("sold_out_millis", Long.class),
                instant(rs, "aggregated_at")), couponId);

        if (summaries.isEmpty()) {
            return new CouponStatsResponse(coupon.getId(), coupon.getName(), coupon.getTotalQuantity(),
                    coupon.getIssueStartAt(), coupon.getIssueEndAt(), false, null, List.of(), List.of());
        }

        List<CouponStatsResponse.Minute> minutes = jdbcTemplate.query("""
                SELECT minute_at, issued_count, cumulative_count FROM coupon_stats_minutes
                WHERE coupon_id = ? ORDER BY minute_at
                """, (rs, i) -> new CouponStatsResponse.Minute(
                instant(rs, "minute_at"), rs.getInt("issued_count"), rs.getInt("cumulative_count")), couponId);

        List<CouponStatsResponse.Failure> failures = jdbcTemplate.query("""
                SELECT failure_reason, request_count FROM coupon_stats_failures
                WHERE coupon_id = ? ORDER BY request_count DESC, failure_reason
                """, (rs, i) -> new CouponStatsResponse.Failure(
                rs.getString("failure_reason"), rs.getInt("request_count")), couponId);

        return new CouponStatsResponse(coupon.getId(), coupon.getName(), coupon.getTotalQuantity(),
                coupon.getIssueStartAt(), coupon.getIssueEndAt(), true, summaries.getFirst(), minutes, failures);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
