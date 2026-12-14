package com.couponrush.search.embedding;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * coupon_embeddings(V13) 읽기·쓰기. JPA 엔티티 대신 SQL — vector 타입을 JPA 로 다루려면 Hibernate 추가 모듈이 필요하고,
 * 검색(E3)도 pgvector 전용 연산자(<=>)라 어차피 SQL 을 쓴다. 벡터는 pgvector 글자 형식 "[0.1,0.2,…]" 로 넘긴다.
 * <p>
 * 쿠폰 글(이름·설명)도 여기서 읽는다 — 이 기능에 필요한 두 열만, 쿠폰 엔티티를 거치지 않고.
 */
@Repository
public class CouponEmbeddingRepository {

    private final JdbcTemplate jdbcTemplate;

    public CouponEmbeddingRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<CouponText> findText(long couponId) {
        return jdbcTemplate.query("SELECT id, name, description FROM coupons WHERE id = ?",
                (rs, i) -> new CouponText(rs.getLong("id"), rs.getString("name"), rs.getString("description")),
                couponId).stream().findFirst();
    }

    /** 벡터가 없거나 다른 모델로 만든 쿠폰, 오래된 것부터 limit 개 */
    public List<CouponText> findStale(String currentModel, int limit) {
        return jdbcTemplate.query("""
                        SELECT c.id, c.name, c.description
                        FROM coupons c
                        LEFT JOIN coupon_embeddings e ON e.coupon_id = c.id
                        WHERE e.coupon_id IS NULL OR e.model <> ?
                        ORDER BY c.id
                        LIMIT ?
                        """,
                (rs, i) -> new CouponText(rs.getLong("id"), rs.getString("name"), rs.getString("description")),
                currentModel, limit);
    }

    /** 쿠폰당 한 줄 — 있으면 덮어쓴다 (생성 직후 계산과 스케줄러가 겹쳐도 같은 값) */
    public void upsert(long couponId, String model, float[] vector, Instant now) {
        jdbcTemplate.update("""
                        INSERT INTO coupon_embeddings (coupon_id, model, embedding, updated_at)
                        VALUES (?, ?, ?::vector, ?)
                        ON CONFLICT (coupon_id) DO UPDATE
                            SET model = EXCLUDED.model, embedding = EXCLUDED.embedding, updated_at = EXCLUDED.updated_at
                        """,
                couponId, model, toPgVector(vector), Timestamp.from(now));
    }

    /**
     * 검색어 벡터와 뜻이 가까운 쿠폰 ID, 가까운 순 (E3). 같은 모델로 만든 벡터끼리만 비교한다 — 모델이 바뀌어 아직 다시 계산하지 않은 줄은 빠진다.
     * {@code <=>} = 코사인 거리(0 같음 ~ 2 반대), 뜻 점수 = 1 − 거리. 벡터가 길이 1로 정규화돼 있어 점수는 내적과 같다.
     * 표가 작아 순차 비교(인덱스 없음) — 쿠폰이 수만 개가 되면 HNSW 인덱스를 검토.
     */
    public List<Long> findNearest(String model, float[] queryVector, double minSimilarity, int limit) {
        String vector = toPgVector(queryVector);
        return jdbcTemplate.query("""
                        SELECT coupon_id
                        FROM coupon_embeddings
                        WHERE model = ? AND embedding <=> ?::vector <= ?
                        ORDER BY embedding <=> ?::vector, coupon_id
                        LIMIT ?
                        """,
                (rs, i) -> rs.getLong("coupon_id"),
                model, vector, 1.0 - minSimilarity, vector, limit);
    }

    static String toPgVector(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 12).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }

    /** 벡터로 바꿀 쿠폰 글. 이름이 앞(최대 128조각에서 잘려도 이름은 남게) */
    public record CouponText(long couponId, String name, String description) {

        public String text() {
            return description == null ? name : name + "\n" + description;
        }
    }
}
