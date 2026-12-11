package com.couponrush.search.embedding;

import com.couponrush.coupon.CouponCreatedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 쿠폰 생성 커밋 후 → 가상 스레드에서 벡터 계산. 관리자 응답은 기다리지 않는다.
 * <p>
 * 스레드 풀 Bean 을 등록하지 않으려고 가상 스레드를 바로 만든다 (Executor Bean 은 Spring 의 다른 기본 실행기 선택을 바꿀 수 있다).
 * 서버가 계산 도중 꺼지면 이 일은 사라지지만 채우기 스케줄러가 다시 채운다.
 */
@Component
public class CouponEmbeddingListener {

    private final CouponEmbeddingService service;

    public CouponEmbeddingListener(CouponEmbeddingService service) {
        this.service = service;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onCouponCreated(CouponCreatedEvent event) {
        if (!service.enabled()) {
            return;
        }
        Thread.ofVirtual().name("coupon-embedding-" + event.couponId())
                .start(() -> service.embedCoupon(event.couponId()));
    }
}
