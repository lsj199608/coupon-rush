package com.couponrush.batch.result;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.item.ItemProcessor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 프로세서: 끝난 이벤트 하나 → 집계 결과. 원본 표(coupons·coupon_issues·issue_requests)를 SQL 로 읽기만 한다.
 *
 * 시각 기준은 coupon_issues.issued_at — 비동기 발급도 컨슈머 처리 시각이 아니라 Redis 판정 시각(requestedAt)을 저장하므로
 * "언제 받았나"(매진 시각·분 단위 추이)로 그대로 쓸 수 있다.
 */
@Component
public class CouponResultCalculator implements ItemProcessor<EndedCoupon, CouponResult> {

    /** 원본 issue_requests 에 사유 없는 FAILED 가 있어도 통계 행(사유 NOT NULL)을 만들 수 있게 */
    static final String UNKNOWN_REASON = "UNKNOWN";

    private static final Logger log = LoggerFactory.getLogger(CouponResultCalculator.class);

    private final JdbcTemplate jdbcTemplate;

    public CouponResultCalculator(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public CouponResult process(EndedCoupon coupon) {
        long id = coupon.id();

        Issued issued = jdbcTemplate.queryForObject("""
                SELECT count(*) AS issued, min(issued_at) AS first_at, max(issued_at) AS last_at
                FROM coupon_issues WHERE coupon_id = ?
                """, (rs, i) -> new Issued(rs.getInt("issued"), instant(rs, "first_at"), instant(rs, "last_at")), id);

        if (issued.count() != coupon.issuedQuantity()) {
            // 카운터(조건부 UPDATE)와 이력 행 수가 다르면 대조 점검과 같은 불변식 위반 — 통계는 실제 행 기준으로 만들고 알린다
            log.warn("발급 카운터와 이력 수가 다름: couponId={}, issued_quantity={}, coupon_issues={}",
                    id, coupon.issuedQuantity(), issued.count());
        }

        // 매진 시각 = total_quantity 번째로 받은 사람의 시각 (같은 시각이면 id 순서)
        Instant soldOutAt = null;
        Long soldOutMillis = null;
        if (issued.count() >= coupon.totalQuantity()) {
            soldOutAt = jdbcTemplate.queryForObject("""
                    SELECT issued_at FROM coupon_issues WHERE coupon_id = ?
                    ORDER BY issued_at, id OFFSET ? LIMIT 1
                    """, (rs, i) -> instant(rs, "issued_at"), id, coupon.totalQuantity() - 1);
            soldOutMillis = Duration.between(coupon.issueStartAt(), soldOutAt).toMillis();
        }

        // 분 단위 추이 (발급이 있던 분만), 누적은 시간 순으로 더한다
        List<CouponResult.Minute> minutes = new ArrayList<>();
        int[] cumulative = {0};
        jdbcTemplate.query("""
                SELECT date_trunc('minute', issued_at) AS minute_at, count(*) AS issued
                FROM coupon_issues WHERE coupon_id = ?
                GROUP BY minute_at ORDER BY minute_at
                """, rs -> {
            int count = rs.getInt("issued");
            cumulative[0] += count;
            minutes.add(new CouponResult.Minute(instant(rs, "minute_at"), count, cumulative[0]));
        }, id);

        // 비동기 요청 결과 (sync 모드로 발급된 이벤트는 행이 없어 0)
        int[] completed = {0};
        List<CouponResult.Failure> failures = new ArrayList<>();
        jdbcTemplate.query("""
                SELECT status, coalesce(failure_reason, ?) AS reason, count(*) AS requests
                FROM issue_requests WHERE coupon_id = ? AND status IN ('COMPLETED', 'FAILED')
                GROUP BY status, reason ORDER BY reason
                """, rs -> {
            if ("COMPLETED".equals(rs.getString("status"))) {
                completed[0] += rs.getInt("requests");
            } else {
                failures.add(new CouponResult.Failure(rs.getString("reason"), rs.getInt("requests")));
            }
        }, UNKNOWN_REASON, id);
        int failed = failures.stream().mapToInt(CouponResult.Failure::requestCount).sum();

        return new CouponResult(id, coupon.totalQuantity(), issued.count(), completed[0], failed,
                issued.firstAt(), issued.lastAt(), soldOutAt, soldOutMillis, List.copyOf(minutes), List.copyOf(failures));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private record Issued(int count, Instant firstAt, Instant lastAt) {
    }
}
