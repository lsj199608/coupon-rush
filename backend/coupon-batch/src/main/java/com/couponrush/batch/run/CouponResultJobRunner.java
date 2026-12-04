package com.couponrush.batch.run;

import com.couponrush.batch.config.CouponBatchProperties;
import com.couponrush.batch.result.CouponResultJobConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

/**
 * 기동하면 Job 을 한 번 실행하고, 결과를 종료 코드로 남긴다 (Boot 기본 실행기 대신 — "기본 날짜 = 어제"와 다시 실행 옵션 때문).
 * <pre>
 *   (인자 없음)               어제(app.batch.zone 기준) 끝난 이벤트 — CronJob 이 매일 새벽 이렇게 부른다
 *   --targetDate=2026-12-03  그 날짜
 *   --rerun                  이미 성공한 날짜를 다시 집계 (식별 파라미터 rerunAt 을 더해 새 실행 단위로. 결과는 지우고 새로 넣기라 같다)
 * </pre>
 * 종료 코드: 0 = 성공 또는 이미 성공한 날짜(중복 실행은 할 일이 없는 것이지 실패가 아님), 1 = 실패 (CronJob 이 실패로 보고 기록).
 */
@Component
@ConditionalOnProperty(name = "app.batch.run-on-startup", havingValue = "true")
public class CouponResultJobRunner implements ApplicationRunner, ExitCodeGenerator {

    static final String RERUN_AT = "rerunAt";

    private static final Logger log = LoggerFactory.getLogger(CouponResultJobRunner.class);

    private final JobLauncher jobLauncher;
    private final Job couponResultJob;
    private final CouponBatchProperties properties;
    private final Clock clock;

    private int exitCode = 1;   // 실행 전에 예외로 끝나도 실패로

    public CouponResultJobRunner(JobLauncher jobLauncher, Job couponResultJob,
                                 CouponBatchProperties properties, Clock clock) {
        this.jobLauncher = jobLauncher;
        this.couponResultJob = couponResultJob;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        LocalDate targetDate = targetDate(args);
        JobParametersBuilder parameters = new JobParametersBuilder()
                .addLocalDate(CouponResultJobConfig.TARGET_DATE, targetDate);
        if (args.containsOption("rerun")) {
            parameters.addString(RERUN_AT, clock.instant().toString());
        }
        JobParameters jobParameters = parameters.toJobParameters();

        try {
            JobExecution execution = jobLauncher.run(couponResultJob, jobParameters);
            exitCode = execution.getStatus() == BatchStatus.COMPLETED ? 0 : 1;
            log.info("결과 집계 끝: targetDate={}, status={}, executionId={}",
                    targetDate, execution.getStatus(), execution.getId());
        } catch (JobInstanceAlreadyCompleteException e) {
            exitCode = 0;
            log.warn("이미 성공한 날짜라 실행하지 않음: targetDate={} (다시 집계하려면 --rerun)", targetDate);
        }
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    private LocalDate targetDate(ApplicationArguments args) {
        List<String> values = args.getOptionValues(CouponResultJobConfig.TARGET_DATE);
        if (values == null || values.isEmpty()) {
            return LocalDate.now(clock.withZone(properties.zone())).minusDays(1);
        }
        return LocalDate.parse(values.getFirst());
    }
}
