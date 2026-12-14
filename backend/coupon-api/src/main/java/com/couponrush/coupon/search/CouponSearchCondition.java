package com.couponrush.coupon.search;

import com.couponrush.coupon.CouponStatus;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 이벤트(쿠폰) 검색 조건 — coupon 패키지 안의 표현. LLM 계약(EventSearchFilter)에 의존하지 않게 따로 둔다
 * (변환은 검색 서비스가 한다. 키워드 검색 fallback 도 같은 조건으로 표현된다).
 * 모든 조건은 AND, 비어 있으면 제한 없음. 기간은 [from, to).
 *
 * @param keywords      이름·설명에 들어 있어야 하는 단어 (대소문자 무시, 부분 일치)
 * @param keywordMatch  ALL = 모든 단어 포함 (LLM 조건), ANY = 하나라도 포함 (키워드 검색 — 질문 속 단어가 다 맞을 리 없으므로)
 * @param statuses      진행 상태 중 하나 (조회 시점의 서버 시각 기준)
 * @param availableOnly 남은 수량이 있는 것만 (Redis 재고 기준)
 * @param semanticIds   뜻으로 가까운 쿠폰 ID, 가까운 순 (7단계 E3 — search 패키지가 벡터로 계산해 넘긴다).
 *                      키워드 조건을 넓힌다: (키워드 일치 OR 이 ID 중 하나). 나머지 조건(상태·기간·수량)은 그대로 걸리고,
 *                      결과는 이 순서가 먼저, 키워드로만 맞은 것은 그 뒤에 원래 순서로. 키워드가 없으면(제한 없음) 쓰지 않는다
 */
public record CouponSearchCondition(
        List<String> keywords,
        KeywordMatch keywordMatch,
        Set<CouponStatus> statuses,
        Instant startFrom,
        Instant startTo,
        Instant endFrom,
        Instant endTo,
        boolean availableOnly,
        List<Long> semanticIds) {

    public enum KeywordMatch { ALL, ANY }

    public CouponSearchCondition {
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
        semanticIds = semanticIds == null ? List.of() : List.copyOf(semanticIds);
        statuses = statuses == null ? Set.of() : Set.copyOf(statuses);
        keywordMatch = keywordMatch == null ? KeywordMatch.ALL : keywordMatch;
    }

    /** 뜻 검색 없이 */
    public CouponSearchCondition(List<String> keywords, KeywordMatch keywordMatch, Set<CouponStatus> statuses,
                                 Instant startFrom, Instant startTo, Instant endFrom, Instant endTo, boolean availableOnly) {
        this(keywords, keywordMatch, statuses, startFrom, startTo, endFrom, endTo, availableOnly, List.of());
    }

    /** 같은 조건 + 뜻으로 가까운 쿠폰 ID (가까운 순) */
    public CouponSearchCondition withSemanticIds(List<Long> ids) {
        return new CouponSearchCondition(keywords, keywordMatch, statuses, startFrom, startTo, endFrom, endTo, availableOnly, ids);
    }

    /** 뜻 검색이 실제로 결과를 넓히는가 — 키워드가 없으면 이미 제한이 없어 쓸 일이 없다 */
    public boolean usesSemantic() {
        return !keywords.isEmpty() && !semanticIds.isEmpty();
    }

    /** 키워드 검색 (LLM 없이) — 단어 중 하나라도 들어 있는 이벤트 */
    public static CouponSearchCondition anyKeyword(List<String> keywords) {
        return new CouponSearchCondition(keywords, KeywordMatch.ANY, Set.of(), null, null, null, null, false);
    }
}
