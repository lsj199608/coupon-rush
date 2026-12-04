package com.couponrush.batch.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.ZoneId;

/**
 * @param runOnStartup 기동하면 바로 Job 을 실행하고 끝낼지 (테스트에서는 false — 테스트가 직접 실행)
 * @param zone         "어제"와 날짜 경계(0시)의 기준 시간대
 * @param chunkSize    이벤트 몇 개마다 커밋할지. 커밋마다 실행 이력에 "어디까지 했나"가 남아 실패 후 재시작 지점이 된다
 */
@ConfigurationProperties("app.batch")
public record CouponBatchProperties(boolean runOnStartup, ZoneId zone, int chunkSize) {
}
