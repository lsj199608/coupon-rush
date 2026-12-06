package com.couponrush.coupon.issue.async;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 비동기 발급 "처리 경로"(Kafka 컨슈머)의 지표 — 5단계에서 메모리 숫자(AtomicLong)로 시작해
 * 10-3a 에서 Micrometer 지표로 바꿨다 (→ /actuator/prometheus 로 나가고 10-4 알림 규칙에 쓸 수 있다).
 * 숫자를 읽는 메서드(failedDeliveries() 등)는 그대로 둬서 기존 신뢰성 테스트가 그대로 쓴다.
 *
 * Prometheus 에서 보이는 이름:
 *   coupon_issue_results_total{status="COMPLETED"|"FAILED", reason="NONE"|실패 사유}
 *       DB 에 확정된 최종 결과. 202 로 접수된 요청이 결국 어떻게 끝났나 (FAILED 사유는 issue_requests.failure_reason 과 같은 값)
 *   coupon_issue_completion_seconds (히스토그램: _bucket/_count/_sum)
 *       접수(Redis 판정 시각) → DB 반영(COMPLETED)까지 걸린 시간. 5단계에서 테스트로만 쟀던 "DB 반영 완료"를 운영에서 본다
 *   coupon_issue_consumer_failed_deliveries_total  처리에 실패한 "시도" 수 (최초 포함 — 재시도 3회 후 DLT 면 4)
 *   coupon_issue_consumer_dlt_published_total      DLT 로 보낸 메시지 수 — 0 이 아니면 사람이 봐야 한다 (10-4 알림 후보)
 *   coupon_issue_consumer_duplicates_skipped_total 이미 결과가 있어 건너뛴 메시지 수 (멱등 처리, 정상)
 *
 * 중복으로 건너뛴 메시지는 results 에 세지 않는다 — 결과는 처음 처리한 쪽이 이미 셌다 (요청 1건 = 결과 1건).
 * 서버가 여러 대면 각자 센다 → Grafana 에서 sum 으로 합쳐 본다.
 */
@Component
public class CouponIssueConsumerMetrics {

    static final String COMPLETED = "COMPLETED";
    static final String FAILED = "FAILED";
    static final String NO_REASON = "NONE";

    /** 처리기가 남기는 FAILED 사유 전부 (CouponIssueEventProcessor). 새 사유를 추가하면 여기에도 — 빠뜨려도 동작은 하고 미리 0 만 안 보인다 */
    static final List<String> FAILURE_REASONS = List.of("DATA_INTEGRITY_VIOLATION", "COUPON_ALREADY_ISSUED", "STOCK_MISMATCH",
            CouponIssueEventProcessor.RETRY_EXHAUSTED, CouponIssueEventProcessor.PUBLISH_CANCELLED);

    private final MeterRegistry registry;
    private final Counter completed;
    private final Map<String, Counter> failedByReason;
    private final Timer completion;
    private final Counter failedDeliveries;
    private final Counter dltPublished;
    private final Counter duplicatesSkipped;

    public CouponIssueConsumerMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.completed = resultCounter(COMPLETED, NO_REASON);
        // 미리 만들어 둔다 → 한 번도 없던 사유도 0 으로 보이고, increase() 가 첫 1건을 놓치지 않는다 (CouponIssueMetrics 와 같은 이유)
        this.failedByReason = FAILURE_REASONS.stream()
                .collect(Collectors.toUnmodifiableMap(Function.identity(), reason -> resultCounter(FAILED, reason)));
        this.completion = Timer.builder("coupon.issue.completion")
                .description("비동기 발급 접수(Redis 판정)부터 DB 반영(COMPLETED)까지 걸린 시간")
                .publishPercentileHistogram()                  // p95 계산용 버킷 (HTTP 요청 시간과 같은 방식)
                .maximumExpectedValue(Duration.ofMinutes(2))   // 버킷 상한 — 5단계 측정에서 최대 경합 12초, 넉넉히
                .register(registry);
        this.failedDeliveries = Counter.builder("coupon.issue.consumer.failed.deliveries")
                .description("발급 이벤트 처리에 실패한 시도 수 (최초 시도 포함)").register(registry);
        this.dltPublished = Counter.builder("coupon.issue.consumer.dlt.published")
                .description("재시도를 다 써서 DLT 로 보낸 발급 이벤트 수").register(registry);
        this.duplicatesSkipped = Counter.builder("coupon.issue.consumer.duplicates.skipped")
                .description("이미 결과가 있어 건너뛴 발급 이벤트 수 (멱등)").register(registry);
    }

    private Counter resultCounter(String status, String reason) {
        return Counter.builder("coupon.issue.results")
                .description("비동기 발급 요청의 최종 결과 (DB 에 확정된 것)")
                .tag("status", status)
                .tag("reason", reason)
                .register(registry);
    }

    /** DB 반영 성공 — 걸린 시간도 함께 기록 */
    void completed(Duration elapsed) {
        completed.increment();
        completion.record(elapsed.isNegative() ? Duration.ZERO : elapsed);   // 서버 간 시계 차이로 음수가 나오면 0 으로
    }

    /** FAILED 확정 (사유는 issue_requests.failure_reason 과 같은 값) */
    void failed(String reason) {
        Counter counter = failedByReason.get(reason);
        // 목록에 없는 사유가 와도 지표를 버리지 않는다 — 그 자리에서 만든다(같은 이름·태그면 registry 가 같은 카운터를 돌려줌)
        (counter != null ? counter : resultCounter(FAILED, reason)).increment();
    }

    void failedDelivery() { failedDeliveries.increment(); }
    void publishedToDlt() { dltPublished.increment(); }
    void skippedDuplicate() { duplicatesSkipped.increment(); }

    // 기존 테스트(CouponIssueConsumerReliabilityTest)가 읽는 값 — Micrometer 카운터는 double 이라 long 으로
    public long failedDeliveries() { return (long) failedDeliveries.count(); }
    public long dltPublished() { return (long) dltPublished.count(); }
    public long duplicatesSkipped() { return (long) duplicatesSkipped.count(); }
}
