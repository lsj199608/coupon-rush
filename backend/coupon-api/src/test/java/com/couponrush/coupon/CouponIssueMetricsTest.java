package com.couponrush.coupon;

import com.couponrush.IntegrationTest;
import com.couponrush.coupon.issue.async.AsyncCouponIssueRequester;
import com.couponrush.coupon.issue.async.CouponIssueKafkaConfig;
import com.couponrush.coupon.issue.async.CouponIssueRequestedEvent;
import com.couponrush.coupon.request.IssueRequestRepository;
import com.couponrush.coupon.stock.RedisCouponStock;
import com.couponrush.coupon.stock.RedisIssueResult;
import com.couponrush.global.error.BusinessException;
import com.couponrush.user.OAuth2Provider;
import com.couponrush.user.User;
import com.couponrush.user.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 10-3a 발급 업무 지표 — 실제 Kafka·Redis·PostgreSQL 로 발급 흐름을 돌리고 카운터가 "한 번씩만" 오르는지 본다.
 *
 * 테스트끼리 같은 컨텍스트(= 같은 MeterRegistry)를 쓰므로 값은 테스트 시작 전 값과의 차이로 본다.
 * (테스트에서는 Prometheus 내보내기가 꺼져 있지만 지표 자체는 메모리 registry 에 쌓인다 — Prometheus 이름은 ManagementPortTest 가 본다)
 */
@IntegrationTest
class CouponIssueMetricsTest {

    private static final Duration WAIT = Duration.ofSeconds(15);

    @Autowired MeterRegistry registry;
    @Autowired AsyncCouponIssueRequester requester;
    @Autowired IssueRequestRepository issueRequestRepository;
    @Autowired RedisCouponStock redisStock;
    @Autowired CouponRepository couponRepository;
    @Autowired UserRepository userRepository;
    @Autowired KafkaTemplate<String, String> kafkaTemplate;
    @Autowired ObjectMapper objectMapper;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired StringRedisTemplate redisTemplate;

    @AfterEach
    void tearDown() {
        ConcurrencyTestSupport.cleanUp(jdbcTemplate, redisTemplate);   // 남은 메시지 처리까지 기다린다 → 다음 테스트 숫자에 섞이지 않음
    }

    @Test
    void 접수된_요청이_DB_에_반영되면_COMPLETED_1건과_걸린_시간_1건이_기록된다() {
        Coupon coupon = openCoupon(5);
        double successBefore = decisions("success");
        double completedBefore = results("COMPLETED", "NONE");
        long timedBefore = completionTimer().count();

        requester.request(coupon.getId(), newUser().getId());

        assertThat(decisions("success") - successBefore).as("판정 통과는 요청 경로에서 바로").isEqualTo(1);
        await().atMost(WAIT).until(() -> results("COMPLETED", "NONE") - completedBefore == 1);
        assertThat(completionTimer().count() - timedBefore).as("반영 시간도 한 번").isEqualTo(1);
        // max() 는 보지 않는다 — 같은 registry 를 쓰는 다른 테스트(AsyncCouponIssueFlowTest)가 일부러 90분 전 시각의 메시지를 보내서
        // 그 값(약 5,400초)이 최댓값으로 남는다. 시간 = 지금 - 판정 시각이라는 계산 자체는 맞게 동작한 것
    }

    @Test
    void 소진으로_거절되면_판정_카운터만_오르고_최종_결과에는_안_잡힌다() {
        Coupon coupon = openCoupon(1);
        requester.request(coupon.getId(), newUser().getId());
        ConcurrencyTestSupport.awaitPendingDrained(redisTemplate);   // 첫 요청의 COMPLETED 가 끝난 뒤부터 센다
        double soldOutBefore = decisions("sold_out");
        double allResultsBefore = allResults();

        assertThatThrownBy(() -> requester.request(coupon.getId(), newUser().getId())).isInstanceOf(BusinessException.class);

        assertThat(decisions("sold_out") - soldOutBefore).isEqualTo(1);
        assertThat(allResults()).as("Kafka 로 안 갔으니 최종 결과도 없다").isEqualTo(allResultsBefore);
    }

    @Test
    void 발행_실패로_취소된_요청은_FAILED_사유별로_센다() throws Exception {
        Coupon coupon = openCoupon(5);
        User user = newUser();
        Instant now = Instant.now();
        CouponIssueRequestedEvent event = new CouponIssueRequestedEvent(UUID.randomUUID().toString(), coupon.getId(), user.getId(), now);
        redisStock.tryIssue(coupon.getId(), user.getId(), now);
        redisStock.restore(coupon.getId(), user.getId(), true, event.requestId());   // 요청 경로가 발행 실패로 보고 되돌림
        double cancelledBefore = results("FAILED", "PUBLISH_CANCELLED");
        double completedBefore = results("COMPLETED", "NONE");

        publish(event);   // 그런데 메시지는 실제로 기록돼 있었다 (AsyncCouponIssueFlowTest 와 같은 상황)

        await().atMost(WAIT).until(() -> issueRequestRepository.existsById(event.requestId()));
        assertThat(results("FAILED", "PUBLISH_CANCELLED") - cancelledBefore).isEqualTo(1);
        assertThat(results("COMPLETED", "NONE")).isEqualTo(completedBefore);
    }

    @Test
    void 같은_메시지가_두_번_와도_COMPLETED_는_한_번만_세고_두_번째는_중복으로_센다() throws Exception {
        Coupon coupon = openCoupon(5);
        User user = newUser();
        Instant now = Instant.now();
        assertThat(redisStock.tryIssue(coupon.getId(), user.getId(), now)).isEqualTo(RedisIssueResult.SUCCESS);
        CouponIssueRequestedEvent event = new CouponIssueRequestedEvent(UUID.randomUUID().toString(), coupon.getId(), user.getId(), now);
        double completedBefore = results("COMPLETED", "NONE");
        double duplicatesBefore = counter("coupon.issue.consumer.duplicates.skipped");

        publish(event);
        publish(event);   // at-least-once 재전송 흉내 (같은 키 = 같은 파티션 → 순서대로 처리)

        await().atMost(WAIT).until(() -> counter("coupon.issue.consumer.duplicates.skipped") - duplicatesBefore == 1);
        assertThat(results("COMPLETED", "NONE") - completedBefore).as("요청 1건 = 결과 1건").isEqualTo(1);
    }

    @Test
    void 최종_결과_카운터는_모든_사유가_0_으로_미리_있다() {
        // Grafana 표에 0 이 보이고, increase() 가 "처음 나온 사유의 첫 1건"을 놓치지 않게
        for (String reason : new String[]{"DATA_INTEGRITY_VIOLATION", "COUPON_ALREADY_ISSUED", "STOCK_MISMATCH",
                "RETRY_EXHAUSTED", "PUBLISH_CANCELLED"}) {
            assertThat(registry.find("coupon.issue.results").tag("status", "FAILED").tag("reason", reason).counter())
                    .as(reason).isNotNull();
        }
        assertThat(registry.find("coupon.issue.results").tag("status", "COMPLETED").counter()).isNotNull();
        assertThat(registry.find("coupon.issue.publish.failures").counter()).isNotNull();
    }

    private double decisions(String result) {
        return registry.get("coupon.issue.decisions").tag("result", result).counter().count();
    }

    private double results(String status, String reason) {
        return registry.get("coupon.issue.results").tag("status", status).tag("reason", reason).counter().count();
    }

    private double allResults() {
        return registry.get("coupon.issue.results").counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private double counter(String name) {
        return registry.get(name).counter().count();
    }

    private io.micrometer.core.instrument.Timer completionTimer() {
        return registry.get("coupon.issue.completion").timer();
    }

    private void publish(CouponIssueRequestedEvent event) throws Exception {
        kafkaTemplate.send(CouponIssueKafkaConfig.TOPIC, String.valueOf(event.eventId()), objectMapper.writeValueAsString(event)).get();
    }

    private Coupon openCoupon(int total) {
        return ConcurrencyTestSupport.saveOpenCoupon(couponRepository, redisStock, total);
    }

    private User newUser() {
        return userRepository.save(User.createSocialUser(OAuth2Provider.KAKAO, "metrics-" + UUID.randomUUID(), "사용자", null));
    }
}
