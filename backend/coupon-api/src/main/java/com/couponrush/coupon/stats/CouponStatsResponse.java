package com.couponrush.coupon.stats;

import java.time.Instant;
import java.util.List;

/**
 * 관리자 결과 통계 (9단계 E6). 값은 coupon-batch 가 집계해 둔 통계 표(V11)에서 읽기만 한다 — 여기서 다시 계산하지 않는다.
 *
 * @param aggregated false 면 아직 집계 전 (이벤트가 안 끝났거나, 끝난 다음 날 새벽 3시 배치 전). 이때 summary 는 null, 목록은 비어 있다
 * @param minutes    발급이 있던 분만 (빈 분은 화면이 0으로 채운다)
 */
public record CouponStatsResponse(
        Long couponId,
        String name,
        int totalQuantity,
        Instant issueStartAt,
        Instant issueEndAt,
        boolean aggregated,
        Summary summary,
        List<Minute> minutes,
        List<Failure> failures) {

    /** @param soldOutAt 다 안 나갔으면 null (soldOutMillis 도) */
    public record Summary(
            int issuedCount,
            int completedRequestCount,
            int failedRequestCount,
            Instant firstIssuedAt,
            Instant lastIssuedAt,
            Instant soldOutAt,
            Long soldOutMillis,
            Instant aggregatedAt) {
    }

    public record Minute(Instant minuteAt, int issuedCount, int cumulativeCount) {
    }

    public record Failure(String reason, int requestCount) {
    }
}
