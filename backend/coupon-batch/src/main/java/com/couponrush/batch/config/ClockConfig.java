package com.couponrush.batch.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** 현재 시각은 Clock 으로 주입 (테스트에서 "어제" 계산을 고정하려고) — coupon-api 와 같은 방식 */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
