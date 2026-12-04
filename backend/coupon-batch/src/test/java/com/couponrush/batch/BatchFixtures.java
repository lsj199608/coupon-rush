package com.couponrush.batch;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 원본 데이터(회원·이벤트·발급·요청 결과) 만들기와 정리. 배치 계정은 원본 표에 못 쓰므로 슈퍼유저(admin)로 넣는다.
 * 테스트마다 하나 만들고 @AfterEach 에서 cleanUp() — FK 순서 issue_requests → coupon_issues → coupons(통계 CASCADE) → users.
 */
public class BatchFixtures {

    private final JdbcTemplate admin = BatchTestDatabase.admin();
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> couponIds = new ArrayList<>();

    public JdbcTemplate admin() {
        return admin;
    }

    public List<Long> couponIds() {
        return List.copyOf(couponIds);
    }

    public long user() {
        long id = admin.queryForObject("""
                INSERT INTO users (provider, provider_id, nickname, role, created_at, updated_at)
                VALUES ('KAKAO', ?, '배치시험', 'USER', now(), now()) RETURNING id
                """, Long.class, "batch-" + UUID.randomUUID());
        userIds.add(id);
        return id;
    }

    public long coupon(int total, int issued, Instant start, Instant end) {
        long id = admin.queryForObject("""
                INSERT INTO coupons (name, total_quantity, issued_quantity, issue_start_at, issue_end_at,
                                     version, created_at, updated_at)
                VALUES ('배치 시험', ?, ?, ?, ?, 0, now(), now()) RETURNING id
                """, Long.class, total, issued, ts(start), ts(end));
        couponIds.add(id);
        return id;
    }

    public long issue(long couponId, long userId, Instant issuedAt) {
        return admin.queryForObject(
                "INSERT INTO coupon_issues (coupon_id, user_id, issued_at) VALUES (?, ?, ?) RETURNING id",
                Long.class, couponId, userId, ts(issuedAt));
    }

    public void completed(long couponId, long userId, long issueId) {
        admin.update("""
                INSERT INTO issue_requests (request_id, coupon_id, user_id, status, coupon_issue_id, requested_at, processed_at)
                VALUES (?, ?, ?, 'COMPLETED', ?, now(), now())
                """, UUID.randomUUID().toString(), couponId, userId, issueId);
    }

    public void failed(long couponId, long userId, String reason) {
        admin.update("""
                INSERT INTO issue_requests (request_id, coupon_id, user_id, status, failure_reason, requested_at, processed_at)
                VALUES (?, ?, ?, 'FAILED', ?, now(), now())
                """, UUID.randomUUID().toString(), couponId, userId, reason);
    }

    public void cleanUp() {
        for (long id : couponIds) {
            admin.update("DELETE FROM issue_requests WHERE coupon_id = ?", id);
            admin.update("DELETE FROM coupon_issues WHERE coupon_id = ?", id);
            admin.update("DELETE FROM coupons WHERE id = ?", id);
        }
        for (long id : userIds) {
            admin.update("DELETE FROM users WHERE id = ?", id);
        }
        couponIds.clear();
        userIds.clear();
    }

    public static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
}
