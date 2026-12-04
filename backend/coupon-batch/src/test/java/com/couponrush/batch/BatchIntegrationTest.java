package com.couponrush.batch;

import org.springframework.batch.test.context.SpringBatchTest;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 배치 통합 테스트 공통 설정 (설정을 같게 해 컨텍스트 하나를 공유).
 * 기동 즉시 실행은 끄고, 테스트가 JobLauncherTestUtils 로 파라미터를 주고 직접 실행한다.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(properties = "app.batch.run-on-startup=false")
@SpringBatchTest
@Import(BatchTestConfiguration.class)
public @interface BatchIntegrationTest {
}
