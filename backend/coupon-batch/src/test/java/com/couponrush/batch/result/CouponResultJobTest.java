package com.couponrush.batch.result;

import com.couponrush.batch.BatchIntegrationTest;
import com.couponrush.batch.BatchFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.test.JobLauncherTestUtils;
import org.springframework.batch.test.JobRepositoryTestUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 결과 집계 Job 을 실제 DB(coupon-api 마이그레이션 적용)에서 배치 계정으로 실행한다.
 * 대상 날짜 2026-12-03(KST) = [2026-12-02T15:00Z, 2026-12-03T15:00Z)
 */
@BatchIntegrationTest
class CouponResultJobTest {

    private static final LocalDate TARGET_DATE = LocalDate.parse("2026-12-03");
    private static final Instant SOLD_OUT_START = Instant.parse("2026-12-03T01:00:00Z");   // 10:00 KST

    @Autowired JobLauncherTestUtils jobLauncherTestUtils;
    @Autowired JobRepositoryTestUtils jobRepositoryTestUtils;

    private final BatchFixtures fixtures = new BatchFixtures();
    private final JdbcTemplate admin = fixtures.admin();

    private long soldOut;        // 재고 3, 3명 발급(매진), 요청 실패 2건
    private long partial;        // 재고 5, 1명 발급
    private long midnightStart;  // 재고 2, 발급 0 — 대상 날짜 0시 정각에 끝남 (포함)
    private long dayBefore;      // 전날 23:59:59 KST 에 끝남 (제외)
    private long nextMidnight;   // 다음 날 0시 정각에 끝남 (제외)

    @BeforeEach
    void setUp() {
        long u1 = fixtures.user(), u2 = fixtures.user(), u3 = fixtures.user(), u4 = fixtures.user();

        soldOut = fixtures.coupon(3, 3, SOLD_OUT_START, Instant.parse("2026-12-03T05:00:00Z"));
        long i1 = fixtures.issue(soldOut, u1, SOLD_OUT_START.plusMillis(500));
        long i2 = fixtures.issue(soldOut, u2, SOLD_OUT_START.plusMillis(1_200));
        long i3 = fixtures.issue(soldOut, u3, SOLD_OUT_START.plusSeconds(65));
        fixtures.completed(soldOut, u1, i1);
        fixtures.completed(soldOut, u2, i2);
        fixtures.completed(soldOut, u3, i3);
        fixtures.failed(soldOut, u4, "RETRY_EXHAUSTED");
        fixtures.failed(soldOut, u4, "DATA_INTEGRITY_VIOLATION");

        partial = fixtures.coupon(5, 1, Instant.parse("2026-12-03T02:00:00Z"), Instant.parse("2026-12-03T14:59:59Z"));
        fixtures.issue(partial, u1, Instant.parse("2026-12-03T02:30:10Z"));

        midnightStart = fixtures.coupon(2, 0, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-02T15:00:00Z"));
        dayBefore = fixtures.coupon(2, 0, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-02T14:59:59Z"));
        nextMidnight = fixtures.coupon(2, 0, Instant.parse("2026-12-03T00:00:00Z"), Instant.parse("2026-12-03T15:00:00Z"));
    }

    @AfterEach
    void tearDown() {
        fixtures.cleanUp();
        jobRepositoryTestUtils.removeJobExecutions();
    }

    @Test
    void 대상_날짜에_끝난_이벤트만_집계한다() throws Exception {
        JobExecution execution = jobLauncherTestUtils.launchJob(parameters(TARGET_DATE));

        assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        StepExecution step = execution.getStepExecutions().iterator().next();
        assertThat(step.getReadCount()).isEqualTo(3);
        assertThat(step.getWriteCount()).isEqualTo(3);
        assertThat(statsCouponIds()).containsExactlyInAnyOrder(soldOut, partial, midnightStart)
                .doesNotContain(dayBefore, nextMidnight);
    }

    @Test
    void 매진된_이벤트의_요약_추이_실패사유() throws Exception {
        JobExecution execution = jobLauncherTestUtils.launchJob(parameters(TARGET_DATE));

        Map<String, Object> stats = stats(soldOut);
        assertThat(stats).containsEntry("total_quantity", 3)
                .containsEntry("issued_count", 3)
                .containsEntry("completed_request_count", 3)
                .containsEntry("failed_request_count", 2)
                .containsEntry("sold_out_millis", 65_000L)
                .containsEntry("job_execution_id", execution.getId());
        assertThat(instant(stats, "first_issued_at")).isEqualTo(SOLD_OUT_START.plusMillis(500));
        assertThat(instant(stats, "last_issued_at")).isEqualTo(SOLD_OUT_START.plusSeconds(65));
        assertThat(instant(stats, "sold_out_at")).isEqualTo(SOLD_OUT_START.plusSeconds(65));

        assertThat(admin.queryForList("""
                SELECT minute_at, issued_count, cumulative_count FROM coupon_stats_minutes
                WHERE coupon_id = ? ORDER BY minute_at
                """, soldOut)).extracting(row -> List.of(instant(row, "minute_at"), row.get("issued_count"), row.get("cumulative_count")))
                .containsExactly(
                        List.of(Instant.parse("2026-12-03T01:00:00Z"), 2, 2),
                        List.of(Instant.parse("2026-12-03T01:01:00Z"), 1, 3));

        assertThat(admin.queryForList("""
                SELECT failure_reason, request_count FROM coupon_stats_failures WHERE coupon_id = ? ORDER BY failure_reason
                """, soldOut)).extracting(row -> List.of(row.get("failure_reason"), row.get("request_count")))
                .containsExactly(List.of("DATA_INTEGRITY_VIOLATION", 1), List.of("RETRY_EXHAUSTED", 1));
    }

    @Test
    void 다_안_나간_이벤트와_발급_0건_이벤트() throws Exception {
        jobLauncherTestUtils.launchJob(parameters(TARGET_DATE));

        Map<String, Object> partialStats = stats(partial);
        assertThat(partialStats).containsEntry("issued_count", 1)
                .containsEntry("completed_request_count", 0)   // sync 모드 발급처럼 issue_requests 가 없으면 0
                .containsEntry("sold_out_at", null)
                .containsEntry("sold_out_millis", null);

        Map<String, Object> emptyStats = stats(midnightStart);
        assertThat(emptyStats).containsEntry("issued_count", 0)
                .containsEntry("first_issued_at", null)
                .containsEntry("last_issued_at", null);
        assertThat(admin.queryForObject(
                "SELECT count(*) FROM coupon_stats_minutes WHERE coupon_id = ?", Integer.class, midnightStart)).isZero();
    }

    @Test
    void 다시_집계하면_결과를_바꿔_넣어_같은_결과가_된다() throws Exception {
        JobExecution first = jobLauncherTestUtils.launchJob(parameters(TARGET_DATE));
        // 그사이 원본이 바뀌었다고 치자 (대조 점검 후 수동 보정 등) — 다시 집계하면 새 값으로 바뀌고 행은 늘지 않는다
        admin.update("DELETE FROM issue_requests WHERE coupon_id = ? AND failure_reason = 'RETRY_EXHAUSTED'", soldOut);

        JobExecution second = jobLauncherTestUtils.launchJob(new JobParametersBuilder(parameters(TARGET_DATE))
                .addString("rerunAt", Instant.now().toString())
                .toJobParameters());

        assertThat(second.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(stats(soldOut)).containsEntry("failed_request_count", 1)
                .containsEntry("job_execution_id", second.getId());
        assertThat(second.getId()).isNotEqualTo(first.getId());
        for (String table : List.of("coupon_stats", "coupon_stats_minutes", "coupon_stats_failures")) {
            assertThat(admin.queryForObject("SELECT count(*) FROM " + table + " WHERE coupon_id = ?", Integer.class, soldOut))
                    .as(table).isEqualTo(table.equals("coupon_stats_minutes") ? 2 : 1);
        }
    }

    private static JobParameters parameters(LocalDate targetDate) {
        return new JobParametersBuilder()
                .addLocalDate(CouponResultJobConfig.TARGET_DATE, targetDate)
                .toJobParameters();
    }

    private List<Long> statsCouponIds() {
        return admin.queryForList("SELECT coupon_id FROM coupon_stats WHERE coupon_id = ANY(?)", Long.class,
                (Object) fixtures.couponIds().toArray(Long[]::new));
    }

    private Map<String, Object> stats(long couponId) {
        return admin.queryForMap("SELECT * FROM coupon_stats WHERE coupon_id = ?", couponId);
    }

    private static Instant instant(Map<String, Object> row, String column) {
        Object value = row.get(column);
        return value == null ? null : ((Timestamp) value).toInstant();
    }
}
