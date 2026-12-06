package com.couponrush.llmservice.chatbot;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 10-3b 챗봇 도구 호출 지표 — {@code llm_chatbot_tool_calls_total{tool, outcome}}.
 * "챗봇이 어떤 도구를 쓰고, 도구가 얼마나 실패하나" (mcp-server·coupon-api 문제가 여기서 먼저 보인다).
 * <ul>
 *   <li>outcome: success(도구가 결과를 줌) / error(도구 오류 — 없는 이벤트, coupon-api 장애 등) / limit(질문당 호출 한도를 넘어 실행 안 함)</li>
 *   <li>tool: mcp-server 의 도구 이름. <b>모델이 지어낸 이름은 other 로 묶는다</b> — 도구 이름은 모델이 정하는 값이라
 *       그대로 태그에 넣으면 이상한 이름마다 시계열이 생길 수 있다. mcp-server 에 도구를 추가하면 여기 목록에도 추가</li>
 * </ul>
 * 모든 조합을 기동 때 0으로 미리 만든다 (10-3a·LlmMetrics 와 같은 규칙).
 */
@Component
public class ChatbotToolMetrics {

    static final List<String> KNOWN_TOOLS = List.of("search_events", "get_event", "get_my_coupons");
    static final String OTHER_TOOL = "other";

    public enum Outcome { SUCCESS, ERROR, LIMIT }

    private final Map<String, Counter> counters = new HashMap<>();

    public ChatbotToolMetrics(MeterRegistry registry) {
        for (String tool : allTools()) {
            for (Outcome outcome : Outcome.values()) {
                counters.put(key(tool, outcome), Counter.builder("llm.chatbot.tool.calls")
                        .description("챗봇이 요청한 도구 호출 (도구·결과별)")
                        .tag("tool", tool).tag("outcome", outcome.name().toLowerCase())
                        .register(registry));
            }
        }
    }

    void record(String toolName, Outcome outcome) {
        String tool = KNOWN_TOOLS.contains(toolName) ? toolName : OTHER_TOOL;
        counters.get(key(tool, outcome)).increment();
    }

    private static List<String> allTools() {
        List<String> tools = new java.util.ArrayList<>(KNOWN_TOOLS);
        tools.add(OTHER_TOOL);
        return tools;
    }

    private static String key(String tool, Outcome outcome) {
        return tool + "|" + outcome;
    }
}
