package com.couponrush.search.embedding;

import com.couponrush.search.dto.SemanticState;
import com.couponrush.search.embedding.EmbeddingClient.QueryEmbedding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 검색 단어 → 뜻으로 가까운 쿠폰 ID (7단계 E3). 검색 서비스가 이 ID 를 쿠폰 검색 조건에 더한다 (키워드 일치 OR 뜻이 가까움).
 * <p>
 * 모델에는 질문 전체가 아니라 <b>뽑힌 단어</b>를 넣는다 — "이번 주 커피 쿠폰"의 "이번 주" 같은 날짜 말은 AI 조건이 따로 거르고,
 * 벡터에 섞이면 뜻을 흐린다.
 * <p>
 * <b>실패는 예외가 아니라 UNAVAILABLE</b> — embedding-service 가 꺼져도 검색은 지금 키워드 결과 그대로 (WARN 만).
 */
@Component
public class SemanticCouponMatcher {

    private static final Logger log = LoggerFactory.getLogger(SemanticCouponMatcher.class);

    private final EmbeddingProperties properties;
    private final EmbeddingClient client;
    private final CouponEmbeddingRepository repository;

    public SemanticCouponMatcher(EmbeddingProperties properties, EmbeddingClient client, CouponEmbeddingRepository repository) {
        this.properties = properties;
        this.client = client;
        this.repository = repository;
    }

    public Match match(List<String> keywords) {
        if (keywords.isEmpty() || !properties.enabled()) {
            return Match.SKIPPED;
        }
        try {
            QueryEmbedding query = client.embedQuery(String.join(" ", keywords));
            if (query.dim() != CouponEmbeddingService.DIMENSION) {
                log.warn("검색어 벡터 크기 {} ≠ 표의 {} — 뜻 검색 없이 키워드 결과만", query.dim(), CouponEmbeddingService.DIMENSION);
                return Match.UNAVAILABLE;
            }
            List<Long> ids = repository.findNearest(query.model(), query.vector(),
                    properties.search().minSimilarity(), properties.search().candidateLimit());
            return new Match(SemanticState.USED, ids);
        } catch (EmbeddingUnavailableException | DataAccessException e) {
            log.warn("뜻 검색을 못 했습니다 — 키워드 결과만: {}", e.getMessage());
            return Match.UNAVAILABLE;
        }
    }

    /** @param ids 뜻으로 가까운 쿠폰 ID, 가까운 순 (USED 가 아니면 빈 목록) */
    public record Match(SemanticState state, List<Long> ids) {

        static final Match SKIPPED = new Match(SemanticState.SKIPPED, List.of());
        static final Match UNAVAILABLE = new Match(SemanticState.UNAVAILABLE, List.of());

        public Match {
            ids = List.copyOf(ids);
        }
    }
}
