package com.couponrush.llm;

import com.couponrush.global.error.BusinessException;
import com.couponrush.llm.contract.LlmFailureReason;
import com.couponrush.llm.contract.LlmRequestType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 10-3b coupon-api 쪽 LLM 요청 지표 — 접수와 마무리는 coupon-api 만 안다 (llm-service 는 "처리"만 안다, LlmMetrics).
 * Prometheus 이름:
 * <ul>
 *   <li>{@code llm_requests_rejected_total{type, reason}} — 접수 단계에서 거절돼 요청 행도 메시지도 안 생긴 수
 *       (rate_limited = 분 한도, daily_limit = 일 한도, budget_exceeded = 오늘 예산 소진)</li>
 *   <li>{@code llm_requests_finished_total{type, status, reason}} — 요청 하나가 끝난 상태 (PENDING → COMPLETED/FAILED 가 실제로 바뀐 순간 1번).
 *       FAILED 사유: llm-service 가 보낸 사유 + coupon-api 가 정하는 TIMEOUT(마감까지 결과 없음)·PUBLISH_FAILED(Kafka 발행 실패)</li>
 *   <li>{@code llm_results_late_total{type}} — 마감(TIMEOUT)·발행 실패로 이미 끝난 요청에 늦게 온 결과 (같은 결과의 재전달은 안 셈). <b>비용은 나갔는데 아무도 못 본 결과</b>라
 *       이게 꾸준히 보이면 마감이 너무 짧거나 모델이 느리다는 신호</li>
 * </ul>
 * 상태가 바뀐 순간(조건부 UPDATE 가 1행)에만 세므로, 같은 결과가 두 번 오거나 결과·TIMEOUT 이 겹쳐도 요청 하나 = 끝 1건이다.
 * 태그는 정해진 값만, 모든 조합을 기동 때 0으로 미리 만든다 (10-3a 와 같은 규칙).
 */
@Component
public class LlmRequestMetrics {

    static final String NO_REASON = "NONE";

    private final Map<String, Counter> rejected = new HashMap<>();
    private final Map<String, Counter> finished = new HashMap<>();
    private final Map<LlmRequestType, Counter> late = new HashMap<>();

    public LlmRequestMetrics(MeterRegistry registry) {
        for (LlmRequestType type : LlmRequestType.values()) {
            for (Rejection reason : Rejection.values()) {
                rejected.put(key(type, reason.name()), Counter.builder("llm.requests.rejected")
                        .description("접수 단계 거절 (한도·예산) — 요청 행·메시지가 생기지 않음")
                        .tag("type", tag(type)).tag("reason", tag(reason))
                        .register(registry));
            }
            finished.put(key(type, NO_REASON), finishedCounter(registry, type, LlmRequestStatus.COMPLETED, NO_REASON));
            for (LlmFailureReason reason : LlmFailureReason.values()) {
                finished.put(key(type, reason.name()), finishedCounter(registry, type, LlmRequestStatus.FAILED, reason.name()));
            }
            late.put(type, Counter.builder("llm.results.late")
                    .description("이미 끝난 요청에 늦게 온 결과 (비용은 나갔는데 버려짐)")
                    .tag("type", tag(type))
                    .register(registry));
        }
    }

    /** 접수 거절 사유 — 에러 코드에서 고른다 */
    enum Rejection {
        RATE_LIMITED, DAILY_LIMIT, BUDGET_EXCEEDED;

        static Optional<Rejection> of(BusinessException e) {
            return switch (e.getErrorCode()) {
                case LLM_RATE_LIMITED -> Optional.of(RATE_LIMITED);
                case LLM_DAILY_LIMIT_EXCEEDED -> Optional.of(DAILY_LIMIT);
                case LLM_BUDGET_EXCEEDED -> Optional.of(BUDGET_EXCEEDED);
                default -> Optional.empty();
            };
        }
    }

    /** 예산·한도 검사에서 나온 거절이면 센다 (그 밖의 예외는 세지 않음) */
    void rejected(LlmRequestType type, BusinessException e) {
        Rejection.of(e).ifPresent(reason -> rejected.get(key(type, reason.name())).increment());
    }

    void completed(LlmRequestType type) {
        finished.get(key(type, NO_REASON)).increment();
    }

    void failed(LlmRequestType type, LlmFailureReason reason) {
        finished.get(key(type, reason.name())).increment();
    }

    /** 일괄 TIMEOUT 정리(스케줄러)는 건수로 */
    void timedOut(LlmRequestType type, int count) {
        if (count > 0) {
            finished.get(key(type, LlmFailureReason.TIMEOUT.name())).increment(count);
        }
    }

    void lateResult(LlmRequestType type) {
        late.get(type).increment();
    }

    private static Counter finishedCounter(MeterRegistry registry, LlmRequestType type, LlmRequestStatus status, String reason) {
        return Counter.builder("llm.requests.finished")
                .description("LLM 요청이 끝난 상태 (PENDING 에서 실제로 바뀐 순간 1번)")
                .tag("type", tag(type)).tag("status", tag(status)).tag("reason", reason)
                .register(registry);
    }

    private static String key(LlmRequestType type, String reason) {
        return type + "|" + reason;
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
