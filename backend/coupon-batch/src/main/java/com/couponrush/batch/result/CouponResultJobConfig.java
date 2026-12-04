package com.couponrush.batch.result;

import com.couponrush.batch.config.CouponBatchProperties;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.database.JdbcPagingItemReader;
import org.springframework.batch.item.database.Order;
import org.springframework.batch.item.database.builder.JdbcPagingItemReaderBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * Job couponResultJob = Step 하나 (chunk 방식):
 * <pre>
 *   리더   endedCouponReader   : targetDate 에 끝난 이벤트를 id 순으로 페이지 단위로 읽는다
 *   프로세서 CouponResultCalculator : 이벤트 하나 → 집계 결과 (원본 표 읽기만)
 *   라이터  couponResultWriter  : 통계 표 3개에 지우고 새로 넣기
 *   chunk-size 개마다 커밋 → 실행 이력(batch.BATCH_STEP_EXECUTION_CONTEXT)에 "어디까지 읽었나"가 남는다
 * </pre>
 * Job 파라미터 targetDate(LocalDate)가 실행 단위다: 같은 날짜로 이미 성공했으면 Spring Batch 가 다시 실행을 거절하고,
 * 실패했으면 같은 날짜로 다시 실행할 때 마지막 커밋 다음부터 이어서 한다.
 */
@Configuration(proxyBeanMethods = false)
public class CouponResultJobConfig {

    public static final String JOB_NAME = "couponResultJob";
    public static final String STEP_NAME = "couponResultStep";
    public static final String TARGET_DATE = "targetDate";

    @Bean
    Job couponResultJob(JobRepository jobRepository, Step couponResultStep) {
        return new JobBuilder(JOB_NAME, jobRepository)
                .start(couponResultStep)
                .build();
    }

    @Bean
    Step couponResultStep(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                          JdbcPagingItemReader<EndedCoupon> endedCouponReader,
                          CouponResultCalculator calculator,
                          CouponResultWriter couponResultWriter,
                          CouponBatchProperties properties) {
        return new StepBuilder(STEP_NAME, jobRepository)
                .<EndedCoupon, CouponResult>chunk(properties.chunkSize(), transactionManager)
                .reader(endedCouponReader)
                .processor(calculator)
                .writer(couponResultWriter)
                .build();
    }

    /**
     * 페이지 리더 (커서 리더가 아니라): 페이지마다 쿼리를 새로 해서 긴 트랜잭션·열린 커서를 쥐지 않고,
     * 마지막으로 읽은 id 를 실행 이력에 남겨 재시작 때 그 다음부터 읽는다 (정렬 키 id 가 유일해야 하는 이유).
     */
    @Bean
    @StepScope
    JdbcPagingItemReader<EndedCoupon> endedCouponReader(
            DataSource dataSource, CouponBatchProperties properties,
            @Value("#{jobParameters['" + TARGET_DATE + "']}") LocalDate targetDate) {
        TargetDateRange range = TargetDateRange.of(targetDate, properties.zone());
        return new JdbcPagingItemReaderBuilder<EndedCoupon>()
                .name("endedCouponReader")
                .dataSource(dataSource)
                .selectClause("SELECT id, total_quantity, issued_quantity, issue_start_at")
                .fromClause("FROM coupons")
                .whereClause("WHERE issue_end_at >= :from AND issue_end_at < :to")
                .parameterValues(Map.of(
                        "from", OffsetDateTime.ofInstant(range.from(), ZoneOffset.UTC),
                        "to", OffsetDateTime.ofInstant(range.to(), ZoneOffset.UTC)))
                .sortKeys(Map.of("id", Order.ASCENDING))
                .pageSize(properties.chunkSize())
                .rowMapper((rs, rowNum) -> new EndedCoupon(
                        rs.getLong("id"),
                        rs.getInt("total_quantity"),
                        rs.getInt("issued_quantity"),
                        rs.getObject("issue_start_at", OffsetDateTime.class).toInstant()))
                .build();
    }

    /** 실행 ID 를 결과에 남기려고 Step 범위 (실행마다 새 라이터) */
    @Bean
    @StepScope
    CouponResultWriter couponResultWriter(JdbcTemplate jdbcTemplate, Clock clock,
                                          @Value("#{stepExecution.jobExecutionId}") Long jobExecutionId) {
        return new CouponResultWriter(jdbcTemplate, clock, jobExecutionId);
    }
}
