package com.couponrush.batch.result;

import java.time.Instant;
import java.util.List;

/**
 * 이벤트 하나의 집계 결과 = 통계 표 3개(coupon_stats / coupon_stats_minutes / coupon_stats_failures)에 들어갈 값.
 * 발급이 0건이면 시각들이 null, 다 안 나갔으면 soldOutAt·soldOutMillis 가 null (DB CHECK 와 같은 규칙).
 */
public record CouponResult(
        long couponId,
        int totalQuantity,
        int issuedCount,
        int completedRequestCount,
        int failedRequestCount,
        Instant firstIssuedAt,
        Instant lastIssuedAt,
        Instant soldOutAt,
        Long soldOutMillis,
        List<Minute> minutes,
        List<Failure> failures) {

    /** 발급이 있던 1분: 그 분 발급 수와 그때까지 누적 */
    public record Minute(Instant minuteAt, int issuedCount, int cumulativeCount) {
    }

    /** issue_requests FAILED 의 사유별 건수 (DB 저장 단계 실패만 — Redis 거절은 기록이 없다) */
    public record Failure(String reason, int requestCount) {
    }
}
