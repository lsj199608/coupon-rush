package com.couponrush.coupon.issue.async;

import com.couponrush.coupon.issue.CouponIssueMetrics;
import com.couponrush.coupon.issue.RedisIssueRejections;
import com.couponrush.coupon.request.PendingIssueRequestStore;
import com.couponrush.coupon.stock.RedisCouponStock;
import com.couponrush.coupon.stock.RedisIssueResult;
import com.couponrush.global.error.BusinessException;
import com.couponrush.global.error.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Kafka 발행 실패처럼 실제 브로커로는 만들기 어려운 경우를 mock 으로 검증한다 */
class AsyncCouponIssueRequesterTest {

    private static final Instant NOW = Instant.parse("2026-11-04T12:00:00Z");

    private final RedisCouponStock stock = mock(RedisCouponStock.class);
    private final RedisIssueRejections rejections = mock(RedisIssueRejections.class);
    private final PendingIssueRequestStore pendingStore = mock(PendingIssueRequestStore.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
    // 10-3a: 지표는 실제 Micrometer 를 메모리 registry 로 — 카운터 값을 그대로 읽어 검증한다
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AsyncCouponIssueRequester requester = new AsyncCouponIssueRequester(stock, rejections, pendingStore,
            kafkaTemplate, new ObjectMapper().registerModule(new JavaTimeModule()), new CouponIssueMetrics(registry),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void 성공하면_쿠폰_ID_를_키로_발행하고_requestId_를_돌려준다() {
        given(stock.tryIssue(1L, 10L, NOW)).willReturn(RedisIssueResult.SUCCESS);
        given(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .willReturn(CompletableFuture.completedFuture(mock(SendResult.class)));

        String requestId = requester.request(1L, 10L);

        assertThat(requestId).hasSize(36);
        verify(pendingStore).save(requestId, 1L, 10L, NOW);
        verify(kafkaTemplate).send(eq("coupon-issue-requests"), eq("1"), org.mockito.ArgumentMatchers.contains(requestId));
    }

    @Test
    void Kafka_발행이_실패하면_Redis_를_되돌리고_503() {
        given(stock.tryIssue(1L, 10L, NOW)).willReturn(RedisIssueResult.SUCCESS);
        given(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .willReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));

        assertThatThrownBy(() -> requester.request(1L, 10L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.COUPON_ISSUE_UNAVAILABLE);

        verify(stock).restore(eq(1L), eq(10L), eq(true), anyString());   // 재고 복구 + Set 에서 제거 (requestId 로 멱등)
        verify(pendingStore).delete(anyString());   // PENDING 도 지운다
        // 10-3a: 판정은 SUCCESS 로 세고, 발행 실패도 따로 센다 (판정 통과 수 - 발행 실패 = 실제로 접수된 수)
        assertThat(decisions("success")).isEqualTo(1);
        assertThat(registry.get("coupon.issue.publish.failures").counter().count()).isEqualTo(1);
    }

    @Test
    void Kafka_send_호출_자체가_예외를_던져도_되돌린다() {
        given(stock.tryIssue(1L, 10L, NOW)).willReturn(RedisIssueResult.SUCCESS);
        given(kafkaTemplate.send(anyString(), anyString(), anyString())).willThrow(new RuntimeException("metadata timeout"));

        assertThatThrownBy(() -> requester.request(1L, 10L)).isInstanceOf(BusinessException.class);

        verify(stock).restore(eq(1L), eq(10L), eq(true), anyString());
    }

    @Test
    void Redis_판정에서_떨어지면_발행하지_않는다() {
        given(stock.tryIssue(1L, 10L, NOW)).willReturn(RedisIssueResult.SOLD_OUT);
        given(rejections.toException(RedisIssueResult.SOLD_OUT, 1L, NOW))
                .willReturn(new BusinessException(ErrorCode.COUPON_SOLD_OUT));

        assertThatThrownBy(() -> requester.request(1L, 10L)).isInstanceOf(BusinessException.class);

        verify(kafkaTemplate, never()).send(anyString(), anyString(), anyString());
        verify(pendingStore, never()).save(anyString(), any(), any(), any());
        // 10-3a: 거절도 결과별로 센다, 발행 실패는 아님
        assertThat(decisions("sold_out")).isEqualTo(1);
        assertThat(decisions("success")).isZero();
        assertThat(registry.get("coupon.issue.publish.failures").counter().count()).isZero();
    }

    @Test
    void 판정_결과_카운터는_한_번도_안_일어난_결과도_0_으로_미리_있다() {
        // 미리 만들어 두는 이유: 그래프에 0 이 보이고, increase() 가 "처음 나온 값의 첫 1건"을 놓치지 않게
        for (RedisIssueResult result : RedisIssueResult.values()) {
            assertThat(decisions(result.name().toLowerCase())).as(result.name()).isZero();
        }
    }

    private double decisions(String result) {
        return registry.get("coupon.issue.decisions").tag("result", result).counter().count();
    }
}
