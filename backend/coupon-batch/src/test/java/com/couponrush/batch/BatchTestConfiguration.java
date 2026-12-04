package com.couponrush.batch;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;

/** 앱은 운영처럼 배치 계정으로 접속한다 (infra/.env 값보다 우선) */
@TestConfiguration(proxyBeanMethods = false)
public class BatchTestConfiguration {

    @Bean
    DynamicPropertyRegistrar batchDataSource() {
        return registry -> {
            registry.add("spring.datasource.url", BatchTestDatabase::jdbcUrl);
            registry.add("spring.datasource.username", () -> BatchTestDatabase.BATCH_USER);
            registry.add("spring.datasource.password", () -> BatchTestDatabase.BATCH_PASSWORD);
        };
    }
}
