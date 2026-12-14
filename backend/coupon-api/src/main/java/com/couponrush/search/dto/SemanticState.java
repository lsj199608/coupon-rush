package com.couponrush.search.dto;

/**
 * 이번 검색 결과에 뜻 검색(벡터, 7단계 E3)을 썼나. 결과를 만든 응답(COMPLETED·FALLBACK)에만 있고 PENDING 은 null.
 * <ul>
 *   <li>USED — 검색어 벡터로 가까운 쿠폰을 찾아 키워드 결과에 더했다 (가까운 쿠폰이 하나도 없었어도 USED)</li>
 *   <li>UNAVAILABLE — embedding-service 가 꺼짐·느림·이상한 응답 → 키워드 결과 그대로</li>
 *   <li>SKIPPED — 쓸 일이 없음: 검색 단어가 없거나(이미 제한 없음) 이 기능이 꺼져 있음(EMBEDDING_API_TOKEN 없음)</li>
 * </ul>
 */
public enum SemanticState {
    USED, UNAVAILABLE, SKIPPED
}
