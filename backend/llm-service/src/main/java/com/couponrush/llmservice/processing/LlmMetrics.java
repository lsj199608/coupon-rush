package com.couponrush.llmservice.processing;

import com.couponrush.llm.contract.LlmFailureReason;
import com.couponrush.llm.contract.LlmRequestType;
import com.couponrush.llm.contract.LlmResultMessage;
import com.couponrush.llm.contract.LlmResultStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 10-3b llm-service 업무 지표 — "AI 기능이 얼마나 쓰이고, 얼마나 실패하고, 토큰을 얼마나 쓰나".
 * Prometheus 이름 (registry 이름의 점 → 밑줄, 카운터는 _total, 타이머는 _seconds):
 * <ul>
 *   <li>{@code llm_requests_processed_total{type, outcome, reason}} — 요청 하나의 처리 결과 (아래 Outcome). reason 은 failed 일 때만, 나머지는 NONE</li>
 *   <li>{@code llm_tokens_total{type, direction}} — 실제 LLM 호출이 쓴 토큰 (input / output). 캐시 응답은 0이라 안 셈</li>
 *   <li>{@code llm_call_seconds{type, status}} — LLM 호출(챗봇은 도구 포함 질문 전체) 시간 히스토그램 → p95</li>
 *   <li>{@code llm_budget_used_tokens} / {@code llm_budget_daily_tokens} — 오늘(한국 날짜) 쓴 토큰 / 하루 예산 (게이지)</li>
 * </ul>
 * <b>태그는 정해진 값만</b>(기능 3종·결과·사유) — 회원 ID·질문 내용은 절대 안 넣는다(값마다 시계열이 생기고, 질문은 개인정보).
 * <b>모든 조합을 기동 때 0으로 미리 만든다</b> — 한 번도 안 일어난 값도 0 으로 보이고, increase() 가 "처음 나온 값의 첫 1건"을 놓치지 않게 (10-3a 와 같은 규칙).
 * <p>
 * 오늘 사용 토큰을 카운터 합이 아니라 Redis 장부를 읽는 게이지로 둔 이유: 예산 판정이 바로 그 장부를 쓰고(같은 숫자를 봐야 함),
 * 카운터는 앱을 재시작하면 0부터라 "오늘" 합계가 틀어지고 한국 날짜 경계도 Prometheus 쪽에서 맞추기 어렵다.
 * llm-service 가 여러 대면 모두 같은 장부를 읽으므로 대시보드에서는 sum 이 아니라 max 로 본다.
 */
@Component
public class LlmMetrics {

    private static final Logger log = LoggerFactory.getLogger(LlmMetrics.class);

    /** 처리 결과 — Prometheus 태그 값은 소문자 */
    public enum Outcome {
        /** LLM 을 불러 결과를 만듦 */
        COMPLETED,
        /** LLM 을 불렀는데 실패 (사유는 reason 태그) */
        FAILED,
        /** 응답 캐시로 답함 (LLM 호출 0, 비용 0) */
        CACHED,
        /** 일일 예산 소진으로 부르지 않음 */
        BUDGET_REJECTED,
        /** 이미 처리한 요청이 다시 옴 → 저장한 결과를 다시 보냄 (Kafka 재전달, LLM 호출 0) */
        REPLAYED,
        /** 마감이 지나 건너뜀 (llm-service 가 밀렸다는 신호) */
        SKIPPED_EXPIRED,
        /** 다른 작업자가 처리 중이라 건너뜀 */
        SKIPPED_IN_PROGRESS,
        /** 모르는 메시지 버전이라 건너뜀 (배포 순서 문제) */
        SKIPPED_UNSUPPORTED_VERSION
    }

    /** llm-service 가 FAILED 로 만드는 사유만 (TIMEOUT·PUBLISH_FAILED 는 coupon-api 가 정하는 사유, BUDGET_EXCEEDED 는 BUDGET_REJECTED 로 따로 셈) */
    static final List<LlmFailureReason> FAILURE_REASONS = List.of(
            LlmFailureReason.LLM_UNAVAILABLE, LlmFailureReason.INVALID_OUTPUT, LlmFailureReason.CONTENT_REFUSED);
    static final String NO_REASON = "NONE";

    private final MeterRegistry registry;
    private final Map<String, Counter> processed = new HashMap<>();
    private final Map<LlmRequestType, Counter> inputTokens = new EnumMap<>(LlmRequestType.class);
    private final Map<LlmRequestType, Counter> outputTokens = new EnumMap<>(LlmRequestType.class);
    private final Map<String, Timer> callTimers = new HashMap<>();

    public LlmMetrics(MeterRegistry registry, UsageLedger usage, Clock clock) {
        this.registry = registry;
        for (LlmRequestType type : LlmRequestType.values()) {
            for (Outcome outcome : Outcome.values()) {
                if (outcome == Outcome.FAILED) {
                    FAILURE_REASONS.forEach(reason -> processedCounter(type, outcome, reason.name()));
                } else {
                    processedCounter(type, outcome, NO_REASON);
                }
            }
            inputTokens.put(type, tokenCounter(type, "input"));
            outputTokens.put(type, tokenCounter(type, "output"));
            for (LlmResultStatus status : LlmResultStatus.values()) {
                callTimers.put(timerKey(type, status), Timer.builder("llm.call")
                        .description("LLM 호출 시간 (챗봇은 모델 ↔ 도구 루프 전체). 예산 거절·캐시는 호출이 없어 안 셈")
                        .tag("type", tag(type)).tag("status", tag(status))
                        .publishPercentileHistogram()                 // 버킷 → Grafana 에서 p95
                        .maximumExpectedValue(Duration.ofMinutes(2))  // 마감 60초 + 여유. 그 위 버킷은 안 만든다
                        .register(registry));
            }
        }
        // 게이지는 Prometheus 가 긁을 때(15초마다) 함수를 불러 값을 읽는다 — 요청 처리 경로에는 아무 비용이 없다
        Gauge.builder("llm.budget.used.tokens", () -> usedTokensOrNaN(usage, clock))
                .description("오늘(한국 날짜) 쓴 LLM 토큰 — 예산 판정과 같은 Redis 장부 llm:usage:{yyyyMMdd}")
                .register(registry);
        Gauge.builder("llm.budget.daily.tokens", usage::dailyBudget)
                .description("하루 토큰 예산 (LLM_DAILY_TOKEN_BUDGET)")
                .register(registry);
    }

    /** 요청 하나의 처리 결과 1건. FAILED 결과의 사유는 결과 메시지에서 꺼낸다 */
    public void processed(LlmRequestType type, Outcome outcome, LlmFailureReason reason) {
        String reasonTag = outcome == Outcome.FAILED && reason != null ? reason.name() : NO_REASON;
        Counter counter = processed.get(processedKey(type, outcome, reasonTag));
        if (counter == null) {
            // 미리 만든 목록에 없는 사유 (예: 계약에 새 사유가 생김) — 새 시계열을 만들지 않고 로그만
            log.warn("지표에 없는 처리 결과 — 세지 않음: type={}, outcome={}, reason={}", type, outcome, reasonTag);
            return;
        }
        counter.increment();
    }

    /** LLM 을 실제로 부른 요청의 토큰과 걸린 시간 (실패해도 쓴 토큰은 셈 — 비용은 이미 나갔다) */
    public void called(LlmRequestType type, LlmResultMessage result, Duration elapsed) {
        inputTokens.get(type).increment(result.inputTokens());
        outputTokens.get(type).increment(result.outputTokens());
        callTimers.get(timerKey(type, result.status())).record(elapsed);
    }

    private void processedCounter(LlmRequestType type, Outcome outcome, String reason) {
        processed.put(processedKey(type, outcome, reason), Counter.builder("llm.requests.processed")
                .description("llm-service 가 요청 하나를 처리한 결과 (기능·결과·실패 사유별)")
                .tag("type", tag(type)).tag("outcome", tag(outcome)).tag("reason", reason)
                .register(registry));
    }

    private Counter tokenCounter(LlmRequestType type, String direction) {
        return Counter.builder("llm.tokens")
                .description("실제 LLM 호출이 쓴 토큰 (fake 제공자는 글자 수로 흉내 낸 값)")
                .tag("type", tag(type)).tag("direction", direction)
                .register(registry);
    }

    /** Redis 를 못 읽으면 NaN — Prometheus 에는 값 없음으로 보이고, 지표 수집 자체가 실패하지는 않는다 */
    private static double usedTokensOrNaN(UsageLedger usage, Clock clock) {
        try {
            return usage.usedTokens(clock.instant());
        } catch (RuntimeException e) {
            log.debug("오늘 사용 토큰을 읽지 못함 (Redis): {}", e.getMessage());
            return Double.NaN;
        }
    }

    private static String processedKey(LlmRequestType type, Outcome outcome, String reason) {
        return type + "|" + outcome + "|" + reason;
    }

    private static String timerKey(LlmRequestType type, LlmResultStatus status) {
        return type + "|" + status;
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
