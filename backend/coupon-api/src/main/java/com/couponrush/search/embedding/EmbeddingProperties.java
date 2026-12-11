package com.couponrush.search.embedding;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * embedding-service 호출 설정 (app.embedding, 7단계 E2).
 *
 * @param token X-Internal-Token 으로 보내는 값 (EMBEDDING_API_TOKEN). 비어 있으면 기능 전체가 꺼진다 —
 *              embedding-service 없이 coupon-api 만 띄우는 개발 방식이 그대로 동작하게
 */
@ConfigurationProperties("app.embedding")
public record EmbeddingProperties(
        @DefaultValue("http://localhost:8085") String baseUrl,
        @DefaultValue("") String token,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("3s") Duration readTimeout,
        @DefaultValue Backfill backfill) {

    public boolean enabled() {
        return token != null && !token.isBlank();
    }

    /** 채우기 스케줄러. 주기·잠금 시간은 @Scheduled·@SchedulerLock 이 설정 문자열로 직접 읽는다 */
    public record Backfill(@DefaultValue("32") int batchSize, @DefaultValue("10") int maxBatchesPerRun) {
    }
}
