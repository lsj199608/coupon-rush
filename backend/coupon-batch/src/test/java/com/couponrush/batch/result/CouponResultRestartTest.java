package com.couponrush.batch.result;

import com.couponrush.batch.BatchFixtures;
import com.couponrush.batch.BatchIntegrationTest;
import com.couponrush.batch.config.CouponBatchProperties;
import com.couponrush.batch.run.CouponResultJobRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.batch.test.JobLauncherTestUtils;
import org.springframework.batch.test.JobRepositoryTestUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실패한 지점부터 다시 시작 (E4).
 * 대상 날짜에 끝난 이벤트 25개, chunk 10 → 묶음 [1~10] [11~20] [21~25].
 * 15번째 이벤트의 원본이 깨져 있어(재고 1인데 발급 이력 2건) 통계 CHECK 에 걸린다 → 두 번째 묶음 전체가 롤백, Job FAILED.
 * 원본을 고친 뒤 같은 날짜로 다시 실행하면 Spring Batch 가 실행 이력에서 "10번째까지 커밋함"을 읽고 11번째부터 이어서 한다.
 *
 * 주의: @SpringBatchTest 는 테스트 클래스에서 StepExecution 을 돌려주는 메서드를 Step 범위용 팩토리로 여겨 먼저 호출한다
 * → StepExecution 을 돌려주는 도우미 메서드를 만들지 않는다.
 */
@BatchIntegrationTest
class CouponResultRestartTest {

    private static final LocalDate TARGET_DATE = LocalDate.parse("2026-12-05");
    private static final Instant START = Instant.parse("2026-12-05T01:00:00Z");   // 10:00 KST
    private static final Instant END = Instant.parse("2026-12-05T05:00:00Z");     // 14:00 KST
    private static final int EVENTS = 25;
    private static final int BROKEN = 15;   // 1부터 센 순서

    @Autowired JobLauncherTestUtils jobLauncherTestUtils;
    @Autowired JobRepositoryTestUtils jobRepositoryTestUtils;
    @Autowired JobLauncher jobLauncher;
    @Autowired Job couponResultJob;
    @Autowired CouponBatchProperties properties;

    private final BatchFixtures fixtures = new BatchFixtures();
    private final JdbcTemplate admin = fixtures.admin();
    private final List<Long> events = new ArrayList<>();   // id 순 = 리더가 읽는 순
    private long extraIssue;

    @BeforeEach
    void setUp() {
        long u1 = fixtures.user();
        long u2 = fixtures.user();
        for (int i = 1; i <= EVENTS; i++) {
            long id = fixtures.coupon(1, i == BROKEN ? 1 : 0, START, END);
            events.add(id);
            if (i == BROKEN) {
                fixtures.issue(id, u1, START.plusSeconds(1));
                // 재고 1인데 두 번째 발급 — 원본 불일치. 집계 결과가 issued_count(2) > total_quantity(1) 이라 DB 가 거부
                extraIssue = fixtures.issue(id, u2, START.plusSeconds(2));
            }
        }
    }

    @AfterEach
    void tearDown() {
        fixtures.cleanUp();
        jobRepositoryTestUtils.removeJobExecutions();
    }

    @Test
    void 실패하면_커밋된_묶음까지만_남고_다시_실행하면_그_다음부터_이어서_한다() throws Exception {
        // 1회차: 두 번째 묶음에서 실패
        JobExecution first = jobLauncherTestUtils.launchJob(parameters());

        assertThat(first.getStatus()).isEqualTo(BatchStatus.FAILED);
        StepExecution firstStep = first.getStepExecutions().iterator().next();
        assertThat(firstStep.getWriteCount()).isEqualTo(10);
        assertThat(firstStep.getCommitCount()).isEqualTo(1);
        assertThat(statsExecutionIds(0, 10)).containsOnly(first.getId());   // 첫 묶음은 남음
        assertThat(statsCount(10, EVENTS)).isZero();                         // 11번째부터는 롤백 — 반쪽 결과 없음

        // 원본을 고친다 (운영이라면 대조 점검으로 원인을 찾아 바로잡은 뒤)
        admin.update("DELETE FROM coupon_issues WHERE id = ?", extraIssue);

        // 2회차: 같은 날짜 = 같은 JobInstance 의 새 실행 → 11번째부터
        JobExecution second = jobLauncherTestUtils.launchJob(parameters());

        assertThat(second.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(second.getJobInstance().getId()).isEqualTo(first.getJobInstance().getId());
        StepExecution secondStep = second.getStepExecutions().iterator().next();
        assertThat(secondStep.getReadCount()).isEqualTo(EVENTS - 10);
        assertThat(secondStep.getWriteCount()).isEqualTo(EVENTS - 10);
        assertThat(statsExecutionIds(0, 10)).containsOnly(first.getId());    // 앞 10개는 다시 하지 않음
        assertThat(statsExecutionIds(10, EVENTS)).containsOnly(second.getId());
        assertThat(admin.queryForObject("SELECT issued_count FROM coupon_stats WHERE coupon_id = ?",
                Integer.class, events.get(BROKEN - 1))).isEqualTo(1);

        // 3회차: 이미 성공한 날짜는 Spring Batch 가 거절 (다시 집계는 --rerun)
        assertThatThrownBy(() -> jobLauncherTestUtils.launchJob(parameters()))
                .isInstanceOf(JobInstanceAlreadyCompleteException.class);
    }

    @Test
    void 실패하면_실행기의_종료_코드가_1이다() throws Exception {
        CouponResultJobRunner runner = new CouponResultJobRunner(jobLauncher, couponResultJob, properties,
                Clock.fixed(Instant.parse("2026-12-05T18:00:00Z"), ZoneOffset.UTC));   // 12-06 03:00 KST = 대상 날짜 다음 날 새벽

        runner.run(new DefaultApplicationArguments("--targetDate=" + TARGET_DATE));

        assertThat(runner.getExitCode()).isEqualTo(1);   // CronJob 이 실패로 기록
        assertThat(statsCount(0, 10)).isEqualTo(10);    // 날짜 거절이 아니라 Job 이 실제로 돌다 실패했다 (첫 묶음은 저장됨)
    }

    private static JobParameters parameters() {
        return new JobParametersBuilder()
                .addLocalDate(CouponResultJobConfig.TARGET_DATE, TARGET_DATE)
                .toJobParameters();
    }

    /** events[from, to) 의 통계를 만든 실행 ID 들 */
    private List<Long> statsExecutionIds(int from, int to) {
        List<Long> ids = events.subList(from, to);
        List<Long> executionIds = admin.queryForList(
                "SELECT job_execution_id FROM coupon_stats WHERE coupon_id = ANY(?)", Long.class,
                (Object) ids.toArray(Long[]::new));
        assertThat(executionIds).as("통계가 있는 이벤트 수").hasSize(ids.size());
        return executionIds;
    }

    private int statsCount(int from, int to) {
        return admin.queryForObject("SELECT count(*) FROM coupon_stats WHERE coupon_id = ANY(?)", Integer.class,
                (Object) events.subList(from, to).toArray(Long[]::new));
    }
}
