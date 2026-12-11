package com.couponrush.coupon;

/**
 * 쿠폰이 만들어졌다 (트랜잭션 안에서 발행 — 받는 쪽은 커밋 후에 처리한다).
 * <p>
 * coupon 은 받는 쪽(의미 검색 벡터 계산, search.embedding)을 모른다 — ArchitectureTest 규칙 "쿠폰 패키지는 검색에 의존하지 않는다".
 * 발급 경로와 무관하다 (생성 때만).
 */
public record CouponCreatedEvent(Long couponId) {
}
