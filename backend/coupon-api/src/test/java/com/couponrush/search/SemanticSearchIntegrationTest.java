package com.couponrush.search;

import com.couponrush.FakeEmbeddingServer;
import com.couponrush.IntegrationTest;
import com.couponrush.coupon.Coupon;
import com.couponrush.coupon.CouponRepository;
import com.couponrush.llm.contract.EventSearchFilter;
import com.couponrush.llm.contract.EventSearchStatus;
import com.couponrush.llm.contract.LlmResultMessage;
import com.couponrush.llm.contract.LlmTopics;
import com.couponrush.llm.contract.LlmUsageKeys;
import com.couponrush.search.embedding.CouponEmbeddingRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 뜻 검색 (7단계 E3) — 실제 Postgres(pgvector) + 가짜 embedding-service(WireMock).
 * 쿠폰 벡터는 직접 넣고(축 방향 단위 벡터 → 뜻 점수를 정확히 정할 수 있다), 검색어 벡터는 스텁이 돌려준다.
 * 키워드 일치 OR 뜻 점수 ≥ 기준값(0.32), 가까운 순이 먼저, 상태·기간 조건은 그대로, embedding-service 문제면 키워드 결과 그대로.
 * <p>
 * 바로 결과가 나오는 길(예산 소진 → 접수 자리 키워드 검색)과 AI 결과(COMPLETED) 길을 모두 본다.
 */
@IntegrationTest
class SemanticSearchIntegrationTest {

    private static final int DIM = FakeEmbeddingServer.DIM;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired CouponRepository couponRepository;
    @Autowired CouponEmbeddingRepository embeddingRepository;
    @Autowired WireMockServer embeddingWireMock;
    @Autowired KafkaTemplate<String, String> kafkaTemplate;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired MeterRegistry registry;

    final Instant now = Instant.now();

    @BeforeEach
    void setUp() {
        embeddingWireMock.resetAll();
        // 쿠폰 글 벡터 요청(생성 직후)은 실패시켜 둔다 — 벡터는 테스트가 직접 넣는다
        embeddingWireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post("/internal/embeddings")
                .withRequestBody(containing("\"passage\"")).willReturn(aResponse().withStatus(503)));
    }

    @AfterEach
    void tearDown() {
        embeddingWireMock.resetAll();
        jdbcTemplate.update("DELETE FROM llm_requests");
        jdbcTemplate.update("DELETE FROM coupons");   // 벡터는 CASCADE
        redisTemplate.delete(redisTemplate.keys("llm:*"));
    }

    // ───────────────────────── helpers ─────────────────────────

    /** 뜻 점수가 정확히 similarity 가 되는 벡터: similarity·e0 + √(1−s²)·e(axis) */
    private static float[] vector(double similarity, int axis) {
        float[] v = new float[DIM];
        v[0] = (float) similarity;
        v[axis] = (float) Math.sqrt(1 - similarity * similarity);
        return v;
    }

    private long open(String name, double similarity, int axis) {
        return withVector(couponRepository.save(Coupon.create(name, 100, now.minus(Duration.ofHours(1)), now.plus(Duration.ofDays(1)))),
                similarity, axis, FakeEmbeddingServer.MODEL);
    }

    private long withVector(Coupon coupon, double similarity, int axis, String model) {
        embeddingRepository.upsert(coupon.getId(), model, vector(similarity, axis), now);
        return coupon.getId();
    }

    /** 검색어 벡터 = e0 (뜻 점수 = 쿠폰 벡터의 첫 칸) */
    private void stubQueryVector() {
        float[] e0 = new float[DIM];
        e0[0] = 1f;
        stubQuery(okJson(json(Map.of("model", FakeEmbeddingServer.MODEL, "dim", DIM, "vectors", List.of(e0)))));
    }

    private void stubQuery(com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder response) {
        embeddingWireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post("/internal/embeddings")
                .withRequestBody(containing("\"query\"")).willReturn(response));
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 오늘 예산을 다 쓴 상태로 검색 → 접수 자리에서 바로 키워드(+뜻) 검색 200 */
    private JsonNode searchNow(String query) throws Exception {
        redisTemplate.opsForHash().put(LlmUsageKeys.usageKey(Instant.now()), LlmUsageKeys.TOTAL_TOKENS, "50000");
        String body = mockMvc.perform(post("/api/coupons/search").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("query", query))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    private JsonNode searchByAi(String query, EventSearchFilter filter) throws Exception {
        String accepted = mockMvc.perform(post("/api/coupons/search").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("query", query))))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        UUID requestId = UUID.fromString(objectMapper.readTree(accepted).get("requestId").asText());
        LlmResultMessage result = LlmResultMessage.searchCompleted(requestId, filter, "fake", 10, 5, false, 3, Instant.now());
        kafkaTemplate.send(LlmTopics.RESULTS, requestId.toString(), objectMapper.writeValueAsString(result)).get();
        return await().atMost(Duration.ofSeconds(15)).until(() -> objectMapper.readTree(
                        mockMvc.perform(get("/api/coupons/search/{id}", requestId)).andReturn().getResponse().getContentAsString()),
                body -> !"PENDING".equals(body.get("status").asText()));
    }

    private static List<String> names(JsonNode body) {
        List<String> names = new ArrayList<>();
        body.get("events").forEach(event -> names.add(event.get("name").asText()));
        return names;
    }

    private double semanticCount(String result) {
        return registry.get("event.search.semantic").tag("result", result).counter().count();
    }

    // ───────────────────────── tests ─────────────────────────

    @Test
    void 키워드가_안_맞아도_뜻이_가까우면_찾고_가까운_순이_먼저다() throws Exception {
        open("커피 할인", 0.6, 1);
        open("아메리카노 1+1", 0.9, 2);
        open("라떼 한 잔", 0.4, 3);
        open("토스트 세트", 0.3, 4);        // 기준값(0.32) 아래
        open("노트북 특가", 0.0, 5);
        couponRepository.save(Coupon.create("커피 원두", 100, now.minus(Duration.ofHours(2)), now.plus(Duration.ofDays(1))));   // 벡터 없음 → 키워드로만
        stubQueryVector();

        JsonNode body = searchNow("커피");

        assertThat(body.get("status").asText()).isEqualTo("FALLBACK");
        assertThat(body.get("semantic").asText()).isEqualTo("USED");
        assertThat(names(body)).containsExactly("아메리카노 1+1", "커피 할인", "라떼 한 잔", "커피 원두");
        embeddingWireMock.verify(postRequestedFor(urlEqualTo("/internal/embeddings"))
                .withRequestBody(equalToJson("""
                        {"texts":["커피"],"kind":"query"}""")));
    }

    @Test
    void AI_조건으로_찾을_때도_뜻_검색을_더하고_상태_조건은_그대로_지킨다() throws Exception {
        open("아메리카노 1+1", 0.9, 1);
        withVector(couponRepository.save(Coupon.create("아메리카노 예정", 100, now.plus(Duration.ofDays(1)), now.plus(Duration.ofDays(2)))),
                0.95, 2, FakeEmbeddingServer.MODEL);   // 가장 가깝지만 아직 시작 전
        open("커피 할인", 0.6, 3);
        stubQueryVector();
        EventSearchFilter filter = new EventSearchFilter(List.of("커피"), Set.of(EventSearchStatus.OPEN), null, null, null, null, false);

        JsonNode body = searchByAi("진행 중인 커피 이번 주", filter);

        assertThat(body.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(body.get("semantic").asText()).isEqualTo("USED");
        assertThat(names(body)).containsExactly("아메리카노 1+1", "커피 할인");
        embeddingWireMock.verify(postRequestedFor(urlEqualTo("/internal/embeddings"))
                .withRequestBody(equalToJson("""
                        {"texts":["커피"],"kind":"query"}""")));   // 질문 전체가 아니라 AI 가 뽑은 단어
    }

    @Test
    void 다른_모델로_만든_벡터는_비교하지_않는다() throws Exception {
        withVector(couponRepository.save(Coupon.create("아메리카노 1+1", 100, now.minus(Duration.ofHours(1)), now.plus(Duration.ofDays(1)))),
                0.9, 1, "old/model@1111111");
        open("커피 할인", 0.6, 2);
        stubQueryVector();

        assertThat(names(searchNow("커피"))).containsExactly("커피 할인");
    }

    @Test
    void 임베딩_서비스가_실패하면_키워드_결과_그대로() throws Exception {
        open("아메리카노 1+1", 0.9, 1);
        open("커피 할인", 0.6, 2);
        stubQuery(aResponse().withStatus(503));
        double unavailable = semanticCount("unavailable");

        JsonNode body = searchNow("커피");

        assertThat(body.get("semantic").asText()).isEqualTo("UNAVAILABLE");
        assertThat(names(body)).containsExactly("커피 할인");
        assertThat(semanticCount("unavailable") - unavailable).isEqualTo(1);
    }

    @Test
    void 임베딩_서비스가_느리면_기다리지_않고_키워드_결과() throws Exception {
        open("아메리카노 1+1", 0.9, 1);
        open("커피 할인", 0.6, 2);
        float[] e0 = new float[DIM];
        e0[0] = 1f;
        stubQuery(okJson(json(Map.of("model", FakeEmbeddingServer.MODEL, "dim", DIM, "vectors", List.of(e0))))
                .withFixedDelay(2_000));   // query-timeout 1초보다 길게

        long started = System.nanoTime();
        JsonNode body = searchNow("커피");

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1_900));
        assertThat(body.get("semantic").asText()).isEqualTo("UNAVAILABLE");
        assertThat(names(body)).containsExactly("커피 할인");
    }

    @Test
    void 검색_단어가_없으면_뜻_검색을_부르지_않는다() throws Exception {
        open("커피 할인", 0.6, 1);
        stubQueryVector();
        double skipped = semanticCount("skipped");

        JsonNode body = searchNow("쿠폰 보여줘");   // 일반어뿐 → 단어 없음 = 전부

        assertThat(body.get("semantic").asText()).isEqualTo("SKIPPED");
        assertThat(names(body)).containsExactly("커피 할인");
        assertThat(semanticCount("skipped") - skipped).isEqualTo(1);
        embeddingWireMock.verify(0, postRequestedFor(urlEqualTo("/internal/embeddings")).withRequestBody(containing("\"query\"")));
    }
}
