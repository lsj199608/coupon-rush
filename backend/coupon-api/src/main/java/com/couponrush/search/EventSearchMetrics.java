package com.couponrush.search;

import com.couponrush.search.dto.SearchFallbackReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 10-3b 자연어 검색 접수 지표 — {@code event_search_requests_total{path, reason}}: 검색 한 번이 접수 때 어느 길로 갔나.
 * <ul>
 *   <li>path=ai, reason=NONE — AI 에게 조건을 맡김 (그 뒤 결과는 llm_requests_finished_total{type="event_search"} 가 센다:
 *       completed = AI 조건으로 검색, failed = 그 사유로 키워드 검색으로 대체)</li>
 *   <li>path=keyword, reason=… — 접수 자리에서 바로 키워드 검색 (한도·예산 소진·AI 접수 실패)</li>
 * </ul>
 * 그래서 "AI 검색이 실제로 몇 %나 쓰였나" = ai 접수 중 completed / 전체 검색. 대시보드가 두 지표를 합쳐 그린다.
 * <p>
 * 결과 조회(GET, 화면이 1초마다 폴링)가 아니라 <b>접수(POST) 때 한 번만</b> 센다 — 조회마다 세면 폴링 횟수만큼 부풀어 오른다.
 * 질문 내용·회원은 태그에 넣지 않는다.
 */
@Component
public class EventSearchMetrics {

    /** 접수 자리에서 키워드로 대신하는 사유 (TIMEOUT 은 접수 뒤에만 생겨서 여기 없다) */
    static final List<SearchFallbackReason> ACCEPT_FALLBACKS = List.of(
            SearchFallbackReason.RATE_LIMITED, SearchFallbackReason.BUDGET_EXCEEDED, SearchFallbackReason.LLM_UNAVAILABLE);

    private final Counter ai;
    private final Map<SearchFallbackReason, Counter> keyword = new EnumMap<>(SearchFallbackReason.class);

    public EventSearchMetrics(MeterRegistry registry) {
        ai = counter(registry, "ai", "NONE");
        ACCEPT_FALLBACKS.forEach(reason -> keyword.put(reason, counter(registry, "keyword", reason.name())));
    }

    void sentToAi() {
        ai.increment();
    }

    void keywordAtAccept(SearchFallbackReason reason) {
        keyword.get(reason).increment();
    }

    private static Counter counter(MeterRegistry registry, String path, String reason) {
        return Counter.builder("event.search.requests")
                .description("자연어 검색 접수 — AI 로 보냈나(ai), 접수 자리에서 키워드 검색으로 대신했나(keyword, 사유)")
                .tag("path", path).tag("reason", reason)
                .register(registry);
    }
}
