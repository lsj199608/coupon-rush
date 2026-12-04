package com.couponrush.batch;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * 끝난 이벤트 결과 집계 배치 (9단계). 웹 서버가 아니라 "실행 → Job 한 번 → 종료" 프로세스.
 * 종료 코드 = Job 결과 (0 성공 / 1 실패) — Kubernetes CronJob 이 실패를 알 수 있게 (CouponResultJobRunner 가 정한다).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class CouponBatchApplication {

    public static void main(String[] args) {
        System.exit(SpringApplication.exit(SpringApplication.run(CouponBatchApplication.class, args)));
    }
}
