package com.couponrush.search.embedding;

import com.couponrush.search.embedding.CouponEmbeddingMetrics.Trigger;
import com.couponrush.search.embedding.CouponEmbeddingRepository.CouponText;
import com.couponrush.search.embedding.EmbeddingClient.Embeddings;
import com.couponrush.search.embedding.EmbeddingClient.ModelInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 쿠폰 벡터 만들기 (7단계 E2). 두 길:
 * <ol>
 *   <li>{@link #embedCoupon} — 쿠폰 생성 커밋 직후 (리스너가 가상 스레드에서 부름)</li>
 *   <li>{@link #backfill} — 채우기 스케줄러: 벡터가 없거나 모델이 다른 쿠폰 (기존 쿠폰·①의 실패·모델 교체를 하나로)</li>
 * </ol>
 * 실패는 예외로 내보내지 않고 로그·지표만 — 쿠폰 생성에도, 스케줄러 스레드에도 번지지 않게. 빠진 것은 다음 backfill 이 채운다.
 */
@Service
public class CouponEmbeddingService {

    /** V13 coupon_embeddings.embedding = vector(768). 다른 크기는 DB 가 거부하므로 그 전에 막는다 (모델 교체 = 마이그레이션 필요 신호) */
    static final int DIMENSION = 768;

    private static final Logger log = LoggerFactory.getLogger(CouponEmbeddingService.class);

    private final EmbeddingProperties properties;
    private final EmbeddingClient client;
    private final CouponEmbeddingRepository repository;
    private final CouponEmbeddingMetrics metrics;
    private final Clock clock;

    public CouponEmbeddingService(EmbeddingProperties properties, EmbeddingClient client,
                                  CouponEmbeddingRepository repository, CouponEmbeddingMetrics metrics, Clock clock) {
        this.properties = properties;
        this.client = client;
        this.repository = repository;
        this.metrics = metrics;
        this.clock = clock;
    }

    public boolean enabled() {
        return properties.enabled();
    }

    /** 쿠폰 하나. 성공하면 true */
    public boolean embedCoupon(long couponId) {
        if (!enabled()) {
            return false;
        }
        try {
            CouponText coupon = repository.findText(couponId).orElse(null);
            if (coupon == null) {   // 그 사이 지워짐 (테스트 정리 등)
                return false;
            }
            Embeddings result = client.embedPassages(List.of(coupon.text()));
            if (!dimensionMatches(result.dim(), result.model())) {
                metrics.failed(Trigger.CREATE);
                return false;
            }
            repository.upsert(couponId, result.model(), result.vectors().getFirst(), now());
            metrics.succeeded(Trigger.CREATE, 1);
            return true;
        } catch (EmbeddingUnavailableException | DataAccessException e) {
            log.warn("쿠폰 {} 벡터를 만들지 못했습니다 — 채우기 스케줄러가 다시 시도합니다: {}", couponId, e.getMessage());
            metrics.failed(Trigger.CREATE);
            return false;
        }
    }

    /** 벡터가 없거나 모델이 다른 쿠폰을 묶음으로 채운다. 저장한 쿠폰 수 */
    public int backfill() {
        if (!enabled()) {
            return 0;
        }
        int total = 0;
        try {
            ModelInfo current = client.info();
            if (!dimensionMatches(current.dim(), current.model())) {
                metrics.failed(Trigger.BACKFILL);
                return 0;
            }
            for (int batch = 0; batch < properties.backfill().maxBatchesPerRun(); batch++) {
                List<CouponText> stale = repository.findStale(current.model(), properties.backfill().batchSize());
                if (stale.isEmpty()) {
                    break;
                }
                total += saveBatch(stale);
                if (stale.size() < properties.backfill().batchSize()) {
                    break;
                }
            }
        } catch (EmbeddingUnavailableException | DataAccessException e) {
            log.warn("쿠폰 벡터 채우기 실패 (이번 차례 {}개 저장) — 다음 주기에 다시: {}", total, e.getMessage());
            metrics.failed(Trigger.BACKFILL);
        }
        if (total > 0) {
            log.info("쿠폰 벡터 {}개를 채웠습니다", total);
        }
        return total;
    }

    private int saveBatch(List<CouponText> coupons) {
        Embeddings result = client.embedPassages(coupons.stream().map(CouponText::text).toList());
        if (!dimensionMatches(result.dim(), result.model())) {
            throw new EmbeddingUnavailableException("벡터 크기가 " + DIMENSION + "이 아닙니다");
        }
        Instant now = now();
        int saved = 0;
        for (int i = 0; i < coupons.size(); i++) {
            try {
                repository.upsert(coupons.get(i).couponId(), result.model(), result.vectors().get(i), now);
                saved++;
            } catch (DataAccessException e) {   // 그 사이 지워진 쿠폰 (FK) — 나머지는 계속
                log.debug("쿠폰 {} 벡터 저장 건너뜀: {}", coupons.get(i).couponId(), e.getMessage());
            }
        }
        metrics.succeeded(Trigger.BACKFILL, saved);
        return saved;
    }

    private boolean dimensionMatches(int dim, String model) {
        if (dim == DIMENSION) {
            return true;
        }
        log.error("embedding-service 모델 {} 의 벡터 크기 {} ≠ 표의 {} — 새 마이그레이션 없이는 저장할 수 없습니다", model, dim, DIMENSION);
        return false;
    }

    /** DB 와 비교할 일이 있으면 같은 값이 되게 마이크로초로 자른다 (CLAUDE.md 주의사항) */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
