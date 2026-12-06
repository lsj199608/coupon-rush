package com.couponrush.coupon.issue;

import com.couponrush.coupon.stock.RedisIssueResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * 10-3a 발급 "요청 경로"의 업무 지표 — 사용자가 [발급 받기]를 누른 순간 정해지는 결과.
 * (DB 에 최종 반영된 결과는 컨슈머 쪽 CouponIssueConsumerMetrics)
 *
 * Prometheus 에서 보이는 이름:
 *   coupon_issue_decisions_total{result="success|duplicate|sold_out|not_in_period|not_ready"}
 *       Redis Lua 판정 결과. 동기·비동기 모드 모두 센다 (판정은 같은 Lua 하나)
 *   coupon_issue_publish_failures_total
 *       비동기 모드에서 판정은 SUCCESS 인데 Kafka 발행이 실패(또는 5초 타임아웃)해 503 을 준 수 — 재고는 되돌림
 *
 * 설계 메모
 * - 태그 값은 정해진 몇 개만 (결과 종류). 쿠폰 ID·회원 ID 는 태그에 넣지 않는다 — 값마다 줄(시계열)이 생겨 Prometheus 가 감당 못 한다.
 *   "이벤트별" 숫자는 9단계 배치 통계(coupon_stats)가 맡는다.
 * - 카운터를 기동 때 모든 결과 값으로 미리 만들어 둔다 → 한 번도 안 일어난 결과도 0 으로 보이고,
 *   Grafana 의 increase() 가 "처음 나온 값의 첫 1건"을 놓치는 문제(10-2 에서 본 것)도 생기지 않는다.
 * - 카운터 +1 은 메모리 숫자 하나 올리는 일(락 없음)이라 발급 응답 속도에 영향이 없다. 앱을 재시작하면 0 부터 — rate()/increase() 가 보정한다.
 */
@Component
public class CouponIssueMetrics {

    private final Map<RedisIssueResult, Counter> decisions = new EnumMap<>(RedisIssueResult.class);
    private final Counter publishFailures;

    public CouponIssueMetrics(MeterRegistry registry) {
        for (RedisIssueResult result : RedisIssueResult.values()) {
            decisions.put(result, Counter.builder("coupon.issue.decisions")
                    .description("Redis 발급 판정 결과별 요청 수")
                    .tag("result", result.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
        this.publishFailures = Counter.builder("coupon.issue.publish.failures")
                .description("판정은 성공했지만 Kafka 발행 실패로 취소(503)된 비동기 발급 요청 수")
                .register(registry);
    }

    /** Lua 판정 직후에 부른다 (SUCCESS 포함 — "몇 명 중 몇 명이 통과했나"를 보려면 전체가 필요) */
    public void decided(RedisIssueResult result) {
        decisions.get(result).increment();
    }

    /** 비동기 발행 실패로 요청을 취소했을 때 */
    public void publishFailed() {
        publishFailures.increment();
    }
}
