package com.couponrush.search.embedding;

import com.couponrush.FakeEmbeddingServer;
import com.couponrush.IntegrationTest;
import com.couponrush.coupon.CouponService;
import com.couponrush.coupon.dto.CouponCreateRequest;
import com.github.tomakehurst.wiremock.WireMockServer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 쿠폰 벡터 저장 (7단계 E2) — 실제 Postgres(pgvector) + 가짜 embedding-service(WireMock).
 * 쿠폰 생성 커밋 후 비동기 계산, 실패해도 쿠폰은 그대로, 채우기 스케줄러(backfill)가 빠진 것·다른 모델을 채운다.
 */
@IntegrationTest
class CouponEmbeddingIntegrationTest {

    @Autowired CouponService couponService;
    @Autowired CouponEmbeddingService embeddingService;
    @Autowired CouponEmbeddingRepository repository;
    @Autowired CouponEmbeddingMetrics metrics;
    @Autowired WireMockServer embeddingWireMock;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired MeterRegistry meterRegistry;
    @Autowired Clock clock;

    private final List<Long> couponIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        embeddingWireMock.resetAll();
    }

    @AfterEach
    void tearDown() {
        embeddingWireMock.resetAll();   // 남은 스텁이 다른 테스트의 검색(뜻 검색)에 번지지 않게
        for (Long id : couponIds) {
            jdbcTemplate.update("DELETE FROM coupons WHERE id = ?", id);   // 벡터는 CASCADE
            redisTemplate.delete(redisTemplate.keys("event:{" + id + "}:*"));
        }
    }

    @Test
    void 쿠폰을_만들면_커밋_후_벡터가_저장된다() {
        stubEmbeddingsOk();
        String name = unique("아메리카노 1+1");

        long id = create(name, "여름 한정");

        await().atMost(Duration.ofSeconds(5)).until(() -> model(id) != null);
        assertThat(model(id)).isEqualTo(FakeEmbeddingServer.MODEL);
        assertThat(dims(id)).isEqualTo(768);
        embeddingWireMock.verify(postRequestedFor(urlEqualTo("/internal/embeddings"))
                .withHeader("X-Internal-Token", containing("test-embedding-token"))
                .withRequestBody(containing(name + "\\n여름 한정"))
                .withRequestBody(containing("\"passage\"")));
    }

    @Test
    void 임베딩_서비스가_실패해도_쿠폰은_만들어지고_채우기가_나중에_채운다() {
        embeddingWireMock.stubFor(post("/internal/embeddings").willReturn(aResponse().withStatus(503)));
        double failuresBefore = counter("coupon.embedding.attempts", "create", "failure");

        long id = create(unique("운동화 할인"), null);

        await().atMost(Duration.ofSeconds(5))
                .until(() -> counter("coupon.embedding.attempts", "create", "failure") > failuresBefore);
        assertThat(couponService.get(id).getName()).startsWith("운동화 할인");   // 쿠폰 생성은 그대로 성공
        assertThat(model(id)).isNull();

        stubInfo(FakeEmbeddingServer.MODEL, 768);
        stubEmbeddingsOk();
        embeddingService.backfill();

        assertThat(model(id)).isEqualTo(FakeEmbeddingServer.MODEL);
    }

    @Test
    void 채우기는_벡터가_없는_쿠폰들을_묶음으로_채운다() {
        List<Long> ids = List.of(insertCoupon(unique("치킨")), insertCoupon(unique("피자")), insertCoupon(unique("영화")));
        stubInfo(FakeEmbeddingServer.MODEL, 768);
        stubEmbeddingsOk();

        int saved = embeddingService.backfill();

        assertThat(saved).isGreaterThanOrEqualTo(3);
        ids.forEach(id -> assertThat(model(id)).isEqualTo(FakeEmbeddingServer.MODEL));
        assertThat(embeddingService.backfill()).isZero();   // 다 채웠으면 다음 차례엔 할 일 없음
    }

    @Test
    void 모델이_바뀌면_채우기가_다시_계산한다() {
        long id = insertCoupon(unique("카페라떼"));
        repository.upsert(id, "old/model@1111111", new float[768], clock.instant());
        stubInfo(FakeEmbeddingServer.MODEL, 768);
        stubEmbeddingsOk();

        embeddingService.backfill();

        assertThat(model(id)).isEqualTo(FakeEmbeddingServer.MODEL);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM coupon_embeddings WHERE coupon_id = ?",
                Integer.class, id)).isEqualTo(1);   // 덮어쓰기 — 줄이 늘지 않는다
    }

    @Test
    void 벡터_크기가_표와_다른_모델이면_저장하지_않는다() {
        long id = insertCoupon(unique("노트북"));
        stubInfo("other/model@2222222", 384);
        stubEmbeddingsOk();

        assertThat(embeddingService.backfill()).isZero();

        assertThat(model(id)).isNull();
        embeddingWireMock.verify(0, postRequestedFor(urlEqualTo("/internal/embeddings")));
    }

    @Test
    void 채우기_중_임베딩_서비스가_꺼지면_예외없이_다음_차례로_넘긴다() {
        insertCoupon(unique("호텔"));
        embeddingWireMock.stubFor(get("/internal/info").willReturn(aResponse().withStatus(503)));

        assertThat(embeddingService.backfill()).isZero();
    }

    @Test
    void 토큰이_없으면_기능이_꺼져_아무것도_부르지_않는다() {
        long id = insertCoupon(unique("항공권"));
        EmbeddingProperties off = new EmbeddingProperties(embeddingWireMock.baseUrl(), "", Duration.ofSeconds(1),
                Duration.ofSeconds(1), Duration.ofSeconds(1), new EmbeddingProperties.Backfill(32, 10),
                new EmbeddingProperties.Search(0.35, 200));
        CouponEmbeddingService disabled = new CouponEmbeddingService(off, new EmbeddingClient(off, RestClient.builder()),
                repository, metrics, clock);

        assertThat(disabled.embedCoupon(id)).isFalse();
        assertThat(disabled.backfill()).isZero();
        assertThat(embeddingWireMock.getAllServeEvents()).isEmpty();
    }

    // ---------- 도우미 ----------

    private long create(String name, String description) {
        Instant start = clock.instant().plusSeconds(3600);
        long id = couponService.create(new CouponCreateRequest(name, description, 10, start, start.plusSeconds(3600))).getId();
        couponIds.add(id);
        return id;
    }

    /** 서비스를 거치지 않고 표에만 (이벤트 없음 = "벡터가 없는 기존 쿠폰") */
    private long insertCoupon(String name) {
        Instant start = clock.instant().plusSeconds(3600);
        long id = jdbcTemplate.queryForObject("""
                INSERT INTO coupons (name, total_quantity, issued_quantity, issue_start_at, issue_end_at,
                                     version, created_at, updated_at)
                VALUES (?, 10, 0, ?, ?, 0, now(), now())
                RETURNING id
                """, Long.class, name, Timestamp.from(start), Timestamp.from(start.plusSeconds(3600)));
        couponIds.add(id);
        return id;
    }

    private void stubEmbeddingsOk() {
        embeddingWireMock.stubFor(post("/internal/embeddings")
                .willReturn(aResponse().withTransformers(FakeEmbeddingServer.TRANSFORMER)));
    }

    private void stubInfo(String model, int dim) {
        embeddingWireMock.stubFor(get("/internal/info").willReturn(okJson(
                "{\"model\":\"" + model + "\",\"dim\":" + dim + "}")));
    }

    private String model(long id) {
        return jdbcTemplate.query("SELECT model FROM coupon_embeddings WHERE coupon_id = ?",
                (rs, i) -> rs.getString(1), id).stream().findFirst().orElse(null);
    }

    private int dims(long id) {
        return jdbcTemplate.queryForObject("SELECT vector_dims(embedding) FROM coupon_embeddings WHERE coupon_id = ?",
                Integer.class, id);
    }

    private double counter(String name, String trigger, String result) {
        return meterRegistry.get(name).tag("trigger", trigger).tag("result", result).counter().count();
    }

    private static String unique(String name) {
        return name + " " + UUID.randomUUID().toString().substring(0, 8);
    }
}
