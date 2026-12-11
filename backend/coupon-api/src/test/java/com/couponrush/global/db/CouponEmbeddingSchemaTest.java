package com.couponrush.global.db;

import com.couponrush.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V13 쿠폰 벡터 표 (7단계 E2) — pgvector 크기 고정, 쿠폰당 한 줄, 쿠폰과 함께 지워짐 */
@IntegrationTest
class CouponEmbeddingSchemaTest {

    private static final Instant START = Instant.parse("2026-12-11T01:00:00Z");

    @Autowired JdbcTemplate jdbcTemplate;

    private long couponId;

    @BeforeEach
    void setUp() {
        couponId = jdbcTemplate.queryForObject("""
                INSERT INTO coupons (name, total_quantity, issued_quantity, issue_start_at, issue_end_at,
                                     version, created_at, updated_at)
                VALUES ('벡터 표 시험', 3, 0, ?, ?, 0, now(), now())
                RETURNING id
                """, Long.class, Timestamp.from(START), Timestamp.from(START.plusSeconds(3600)));
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM coupons WHERE id = ?", couponId);
    }

    @Test
    void 벡터_768개를_저장하고_쿠폰을_지우면_함께_지워진다() {
        insert(couponId, 768);
        assertThat(count()).isEqualTo(1);

        jdbcTemplate.update("DELETE FROM coupons WHERE id = ?", couponId);   // 파생 데이터라 CASCADE

        assertThat(count()).isZero();
    }

    @Test
    void 크기가_다른_벡터는_DB_가_거부한다() {
        assertThatThrownBy(() -> insert(couponId, 384))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("expected 768 dimensions");
    }

    @Test
    void 쿠폰당_한_줄이다() {
        insert(couponId, 768);

        assertThatThrownBy(() -> insert(couponId, 768)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 없는_쿠폰의_벡터는_DB_가_거부한다() {
        assertThatThrownBy(() -> insert(-1L, 768)).isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insert(long id, int dim) {
        String vector = IntStream.range(0, dim).mapToObj(i -> "0.01").collect(Collectors.joining(",", "[", "]"));
        jdbcTemplate.update("INSERT INTO coupon_embeddings VALUES (?, 'test-model@0', ?::vector, now())", id, vector);
    }

    private int count() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM coupon_embeddings WHERE coupon_id = ?",
                Integer.class, couponId);
    }
}
