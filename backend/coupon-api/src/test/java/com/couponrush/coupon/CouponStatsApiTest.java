package com.couponrush.coupon;

import com.couponrush.IntegrationTest;
import com.couponrush.auth.AuthService;
import com.couponrush.user.OAuth2Provider;
import com.couponrush.user.Role;
import com.couponrush.user.User;
import com.couponrush.user.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /api/admin/coupons/{id}/stats — 배치가 만든 통계 표를 그대로 보여 준다 (통계 행은 테스트가 직접 넣는다) */
@IntegrationTest
class CouponStatsApiTest {

    private static final Instant START = Instant.parse("2026-12-03T01:00:00Z");

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired UserRepository userRepository;
    @Autowired AuthService authService;

    private String adminToken;
    private long couponId;

    @BeforeEach
    void setUp() {
        adminToken = authService.login(newUser().getId(), Role.ADMIN).accessToken();
        couponId = jdbcTemplate.queryForObject("""
                INSERT INTO coupons (name, total_quantity, issued_quantity, issue_start_at, issue_end_at,
                                     version, created_at, updated_at)
                VALUES ('통계 화면 시험', 3, 3, ?, ?, 0, now(), now()) RETURNING id
                """, Long.class, ts(START), ts(START.plusSeconds(3600)));
    }

    @AfterEach
    void tearDown() {
        ConcurrencyTestSupport.cleanUp(jdbcTemplate, redisTemplate);   // coupons 삭제 → 통계 행 CASCADE
    }

    @Test
    void 집계된_이벤트는_요약_추이_실패사유를_준다() throws Exception {
        jdbcTemplate.update("""
                INSERT INTO coupon_stats (coupon_id, total_quantity, issued_count, completed_request_count, failed_request_count,
                                          first_issued_at, last_issued_at, sold_out_at, sold_out_millis, job_execution_id, aggregated_at)
                VALUES (?, 3, 3, 3, 3, ?, ?, ?, 65000, 7, ?)
                """, couponId, ts(START.plusMillis(500)), ts(START.plusSeconds(65)), ts(START.plusSeconds(65)),
                ts(Instant.parse("2026-12-03T18:00:00Z")));
        jdbcTemplate.update("INSERT INTO coupon_stats_minutes VALUES (?, ?, 2, 2), (?, ?, 1, 3)",
                couponId, ts(START), couponId, ts(START.plusSeconds(60)));
        jdbcTemplate.update("INSERT INTO coupon_stats_failures VALUES (?, 'RETRY_EXHAUSTED', 1), (?, 'DATA_INTEGRITY_VIOLATION', 2)",
                couponId, couponId);

        mockMvc.perform(get("/api/admin/coupons/{id}/stats", couponId).header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.aggregated").value(true))
                .andExpect(jsonPath("$.name").value("통계 화면 시험"))
                .andExpect(jsonPath("$.totalQuantity").value(3))
                .andExpect(jsonPath("$.summary.issuedCount").value(3))
                .andExpect(jsonPath("$.summary.soldOutMillis").value(65000))
                .andExpect(jsonPath("$.summary.soldOutAt").value("2026-12-03T01:01:05Z"))
                .andExpect(jsonPath("$.minutes.length()").value(2))
                .andExpect(jsonPath("$.minutes[1].minuteAt").value("2026-12-03T01:01:00Z"))
                .andExpect(jsonPath("$.minutes[1].cumulativeCount").value(3))
                // 많은 사유부터
                .andExpect(jsonPath("$.failures[0].reason").value("DATA_INTEGRITY_VIOLATION"))
                .andExpect(jsonPath("$.failures[0].requestCount").value(2));
    }

    @Test
    void 집계_전이면_aggregated_false_와_빈_목록() throws Exception {
        mockMvc.perform(get("/api/admin/coupons/{id}/stats", couponId).header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.aggregated").value(false))
                .andExpect(jsonPath("$.summary").value(nullValue()))
                .andExpect(jsonPath("$.minutes.length()").value(0))
                .andExpect(jsonPath("$.issueEndAt").value("2026-12-03T02:00:00Z"));
    }

    @Test
    void 없는_이벤트는_404() throws Exception {
        mockMvc.perform(get("/api/admin/coupons/{id}/stats", Long.MAX_VALUE).header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("COUPON_NOT_FOUND"));
    }

    @Test
    void 일반_회원은_403() throws Exception {
        String userToken = authService.login(newUser().getId(), Role.USER).accessToken();

        mockMvc.perform(get("/api/admin/coupons/{id}/stats", couponId).header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken))
                .andExpect(status().isForbidden());
    }

    private User newUser() {
        return userRepository.save(User.createSocialUser(OAuth2Provider.KAKAO, "stats-" + UUID.randomUUID(), "관리자", null));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
}
