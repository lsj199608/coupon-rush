package com.couponrush.search.embedding;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * embedding-service 호출 설정 (app.embedding, 7단계 E2).
 *
 * @param readTimeout  쿠폰 글 벡터(생성 직후·채우기) 응답 대기 — 뒤에서 도는 일이라 넉넉히
 * @param queryTimeout 검색어 벡터 응답 대기 (E3) — 사람이 기다리는 자리라 짧게. 넘으면 뜻 검색 없이 키워드 결과
 * @param token X-Internal-Token 으로 보내는 값 (EMBEDDING_API_TOKEN). 비어 있으면 기능 전체가 꺼진다 —
 *              embedding-service 없이 coupon-api 만 띄우는 개발 방식이 그대로 동작하게
 */
@ConfigurationProperties("app.embedding")
public record EmbeddingProperties(
        @DefaultValue("http://localhost:8085") String baseUrl,
        @DefaultValue("") String token,
        @DefaultValue("1s") Duration connectTimeout,
        @DefaultValue("3s") Duration readTimeout,
        @DefaultValue("1s") Duration queryTimeout,
        @DefaultValue Backfill backfill,
        @DefaultValue Search search) {

    public boolean enabled() {
        return token != null && !token.isBlank();
    }

    /** 채우기 스케줄러. 주기·잠금 시간은 @Scheduled·@SchedulerLock 이 설정 문자열로 직접 읽는다 */
    /**
     * 검색 (E3).
     * @param minSimilarity 뜻 점수(1 − 코사인 거리)가 이 값 이상이면 키워드가 안 맞아도 결과에 넣는다. E4 평가 세트로 정함 (embedding-service/eval)
     * @param candidateLimit 뜻으로 가까운 쿠폰 후보 최대 개수 (상태·기간 조건은 그다음에 걸린다)
     */
    public record Search(@DefaultValue("0.32") double minSimilarity, @DefaultValue("200") int candidateLimit) {
    }

    public record Backfill(@DefaultValue("32") int batchSize, @DefaultValue("10") int maxBatchesPerRun) {
    }
}
