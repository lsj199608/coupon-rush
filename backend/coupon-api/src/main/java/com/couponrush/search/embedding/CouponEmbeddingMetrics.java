package com.couponrush.search.embedding;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Map;

/**
 * 쿠폰 벡터 지표 (7단계 E2) — 태그는 정해진 값만(쿠폰 ID 없음), 기동 때 모든 조합을 미리 만든다.
 * <ul>
 *   <li>{@code coupon_embedding_attempts_total{trigger, result}} — embedding-service 호출 한 번 (create = 쿠폰 하나, backfill = 묶음 하나)</li>
 *   <li>{@code coupon_embedding_saved_total{trigger}} — 저장한 쿠폰 수</li>
 * </ul>
 */
@Component
public class CouponEmbeddingMetrics {

    public enum Trigger { CREATE, BACKFILL }

    private final Map<Trigger, Counter> success = new EnumMap<>(Trigger.class);
    private final Map<Trigger, Counter> failure = new EnumMap<>(Trigger.class);
    private final Map<Trigger, Counter> saved = new EnumMap<>(Trigger.class);

    public CouponEmbeddingMetrics(MeterRegistry registry) {
        for (Trigger trigger : Trigger.values()) {
            String tag = trigger.name().toLowerCase();
            success.put(trigger, attempts(registry, tag, "success"));
            failure.put(trigger, attempts(registry, tag, "failure"));
            saved.put(trigger, Counter.builder("coupon.embedding.saved")
                    .description("저장한 쿠폰 벡터 수")
                    .tag("trigger", tag)
                    .register(registry));
        }
    }

    void succeeded(Trigger trigger, int savedCount) {
        success.get(trigger).increment();
        saved.get(trigger).increment(savedCount);
    }

    void failed(Trigger trigger) {
        failure.get(trigger).increment();
    }

    private static Counter attempts(MeterRegistry registry, String trigger, String result) {
        return Counter.builder("coupon.embedding.attempts")
                .description("embedding-service 로 쿠폰 벡터를 만든 시도 (create = 쿠폰 하나, backfill = 묶음 하나)")
                .tag("trigger", trigger).tag("result", result)
                .register(registry);
    }
}
