package com.couponrush.batch.run;

import com.couponrush.batch.BatchIntegrationTest;
import com.couponrush.batch.config.CouponBatchProperties;
import com.couponrush.batch.result.CouponResultJobConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.explore.JobExplorer;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.test.JobRepositoryTestUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 기동 실행기: 기본 날짜(어제, KST), 이미 성공한 날짜(실행 안 함, 종료 코드 0), --rerun(새 실행).
 * 실행기는 테스트 컨텍스트에서 꺼져 있어(run-on-startup=false) 직접 만든다. 대상 이벤트는 없어도 된다 — 실행 단위만 본다.
 */
@BatchIntegrationTest
class CouponResultJobRunnerTest {

    /** 2026-12-04 00:30 KST — 한국 날짜로 "어제"는 12-03 (UTC 날짜로 계산하면 12-02 가 되는 시각) */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-03T15:30:00Z"), ZoneOffset.UTC);

    @Autowired JobLauncher jobLauncher;
    @Autowired Job couponResultJob;
    @Autowired CouponBatchProperties properties;
    @Autowired JobExplorer jobExplorer;
    @Autowired JobRepositoryTestUtils jobRepositoryTestUtils;

    @AfterEach
    void tearDown() {
        jobRepositoryTestUtils.removeJobExecutions();
    }

    @Test
    void 인자가_없으면_한국_날짜로_어제를_집계한다() throws Exception {
        CouponResultJobRunner runner = runner();
        runner.run(new DefaultApplicationArguments());

        assertThat(runner.getExitCode()).isZero();
        assertThat(executions()).singleElement()
                .extracting(e -> e.getJobParameters().getLocalDate(CouponResultJobConfig.TARGET_DATE))
                .isEqualTo(LocalDate.parse("2026-12-03"));
    }

    @Test
    void 이미_성공한_날짜는_실행하지_않고_성공으로_끝난다() throws Exception {
        runner().run(new DefaultApplicationArguments("--targetDate=2026-11-30"));

        CouponResultJobRunner again = runner();
        again.run(new DefaultApplicationArguments("--targetDate=2026-11-30"));

        assertThat(again.getExitCode()).isZero();
        assertThat(executions()).hasSize(1);
    }

    @Test
    void rerun_이면_같은_날짜도_새로_실행한다() throws Exception {
        runner().run(new DefaultApplicationArguments("--targetDate=2026-11-30"));

        CouponResultJobRunner rerun = runner();
        rerun.run(new DefaultApplicationArguments("--targetDate=2026-11-30", "--rerun"));

        assertThat(rerun.getExitCode()).isZero();
        assertThat(executions()).hasSize(2);
    }

    @Test
    void 오늘이나_미래_날짜는_실행하지_않고_실패로_끝난다() throws Exception {
        for (String date : List.of("2026-12-04", "2026-12-12")) {   // CLOCK 의 한국 날짜 = 12-04
            CouponResultJobRunner runner = runner();
            runner.run(new DefaultApplicationArguments("--targetDate=" + date));

            assertThat(runner.getExitCode()).as(date).isEqualTo(1);
        }
        assertThat(executions()).isEmpty();
    }

    private CouponResultJobRunner runner() {
        return new CouponResultJobRunner(jobLauncher, couponResultJob, properties, CLOCK);
    }

    private List<JobExecution> executions() {
        return jobExplorer.getJobInstances(CouponResultJobConfig.JOB_NAME, 0, 100).stream()
                .flatMap(instance -> jobExplorer.getJobExecutions(instance).stream())
                .toList();
    }
}
