package com.couponrush.search.embedding;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 1분마다 빠진 쿠폰 벡터를 채운다 (기존 쿠폰·생성 직후 실패·모델 교체). 토큰이 없으면 아무것도 안 한다.
 * 서버가 여러 대면 ShedLock 으로 한 대만 — 둘이 돌아도 같은 값을 덮어쓸 뿐이지만 embedding-service 호출이 서버 수만큼 늘어서.
 * app.embedding.backfill.enabled=false 로 끌 수 있다 (테스트에서는 끄고 backfill() 을 직접 부른다).
 */
@Component
@ConditionalOnProperty(name = "app.embedding.backfill.enabled", havingValue = "true", matchIfMissing = true)
public class CouponEmbeddingBackfillScheduler {

    static final String LOCK_NAME = "coupon-embedding-backfill";

    private final CouponEmbeddingService service;

    public CouponEmbeddingBackfillScheduler(CouponEmbeddingService service) {
        this.service = service;
    }

    @Scheduled(initialDelayString = "${app.embedding.backfill.initial-delay:PT30S}",
            fixedDelayString = "${app.embedding.backfill.interval:PT1M}")
    @SchedulerLock(name = LOCK_NAME,
            lockAtLeastFor = "${app.embedding.backfill.lock-at-least-for:PT50S}",
            lockAtMostFor = "${app.embedding.backfill.lock-at-most-for:PT5M}")
    public void backfill() {
        if (service.enabled()) {
            service.backfill();
        }
    }
}
