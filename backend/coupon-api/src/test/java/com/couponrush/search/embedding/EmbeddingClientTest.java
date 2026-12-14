package com.couponrush.search.embedding;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** embedding-service HTTP 호출 — 요청 모양, 응답 검사, 실패를 한 예외로 (Spring 없이 WireMock 만) */
class EmbeddingClientTest {

    private static final String TOKEN = "client-test-token";

    private WireMockServer server;
    private EmbeddingClient client;

    @BeforeEach
    void setUp() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        client = clientFor(server.baseUrl(), Duration.ofMillis(500));
    }

    @AfterEach
    void tearDown() {
        server.stop();
    }

    @Test
    void 쿠폰_글을_passage_로_보내고_벡터를_받는다() {
        server.stubFor(post("/internal/embeddings").willReturn(okJson("""
                {"model":"m@1","dim":2,"vectors":[[0.6,0.8],[1.0,0.0]],"extra":"무시"}""")));

        EmbeddingClient.Embeddings result = client.embedPassages(List.of("아메리카노\n설명", "운동화"));

        assertThat(result.model()).isEqualTo("m@1");
        assertThat(result.dim()).isEqualTo(2);
        assertThat(result.vectors()).hasSize(2);
        assertThat(result.vectors().getFirst()).containsExactly(0.6f, 0.8f);
        server.verify(postRequestedFor(urlEqualTo("/internal/embeddings"))
                .withHeader("X-Internal-Token", equalTo(TOKEN))
                .withRequestBody(equalToJson("""
                        {"texts":["아메리카노\\n설명","운동화"],"kind":"passage"}""")));
    }

    @Test
    void 검색어는_query_로_보내고_벡터_하나를_받는다() {
        server.stubFor(post("/internal/embeddings").willReturn(okJson("""
                {"model":"m@1","dim":2,"vectors":[[0.6,0.8]]}""")));

        EmbeddingClient.QueryEmbedding result = client.embedQuery("커피");

        assertThat(result.model()).isEqualTo("m@1");
        assertThat(result.vector()).containsExactly(0.6f, 0.8f);
        server.verify(postRequestedFor(urlEqualTo("/internal/embeddings"))
                .withRequestBody(equalToJson("""
                        {"texts":["커피"],"kind":"query"}""")));
    }

    @Test
    void 검색어는_쿠폰_글보다_짧게_기다린다() {
        server.stubFor(post("/internal/embeddings").willReturn(okJson("""
                {"model":"m@1","dim":2,"vectors":[[0.6,0.8]]}""").withFixedDelay(700)));
        EmbeddingProperties properties = new EmbeddingProperties(server.baseUrl(), TOKEN, Duration.ofMillis(500), Duration.ofSeconds(3),
                Duration.ofMillis(300), new EmbeddingProperties.Backfill(32, 10), new EmbeddingProperties.Search(0.35, 200));
        EmbeddingClient split = new EmbeddingClient(properties, RestClient.builder());

        assertThatThrownBy(() -> split.embedQuery("커피")).isInstanceOf(EmbeddingUnavailableException.class);
        assertThat(split.embedPassages(List.of("커피")).vectors()).hasSize(1);
    }

    @Test
    void 모델_정보를_읽는다() {
        server.stubFor(get("/internal/info").willReturn(okJson("""
                {"model":"m@1","dim":768}""")));

        assertThat(client.info()).isEqualTo(new EmbeddingClient.ModelInfo("m@1", 768));
    }

    @Test
    void 인증_실패_서버_오류는_임베딩_불가() {
        server.stubFor(post("/internal/embeddings").willReturn(aResponse().withStatus(401)));
        server.stubFor(get("/internal/info").willReturn(aResponse().withStatus(503)));

        assertThatThrownBy(() -> client.embedPassages(List.of("a"))).isInstanceOf(EmbeddingUnavailableException.class);
        assertThatThrownBy(() -> client.info()).isInstanceOf(EmbeddingUnavailableException.class);
    }

    @Test
    void 응답이_늦으면_시간_초과로_임베딩_불가() {
        server.stubFor(post("/internal/embeddings").willReturn(okJson("""
                {"model":"m@1","dim":1,"vectors":[[1.0]]}""").withFixedDelay(2_000)));

        long started = System.nanoTime();
        assertThatThrownBy(() -> client.embedPassages(List.of("a"))).isInstanceOf(EmbeddingUnavailableException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1_500));
    }

    @Test
    void 서버가_꺼져_있으면_임베딩_불가() {
        String url = server.baseUrl();
        server.stop();
        EmbeddingClient downClient = clientFor(url, Duration.ofMillis(500));

        assertThatThrownBy(() -> downClient.embedPassages(List.of("a"))).isInstanceOf(EmbeddingUnavailableException.class);
    }

    @Test
    void 벡터_개수나_크기가_맞지_않으면_임베딩_불가() {
        server.stubFor(post("/internal/embeddings").willReturn(okJson("""
                {"model":"m@1","dim":2,"vectors":[[0.6,0.8]]}""")));
        assertThatThrownBy(() -> client.embedPassages(List.of("a", "b"))).isInstanceOf(EmbeddingUnavailableException.class);

        server.stubFor(post("/internal/embeddings").willReturn(okJson("""
                {"model":"m@1","dim":3,"vectors":[[0.6,0.8]]}""")));
        assertThatThrownBy(() -> client.embedPassages(List.of("a"))).isInstanceOf(EmbeddingUnavailableException.class);
    }

    @Test
    void 쿠폰_글은_이름이_먼저고_설명이_없으면_이름만() {
        assertThat(new CouponEmbeddingRepository.CouponText(1, "아메리카노", "여름 한정").text()).isEqualTo("아메리카노\n여름 한정");
        assertThat(new CouponEmbeddingRepository.CouponText(1, "아메리카노", null).text()).isEqualTo("아메리카노");
    }

    @Test
    void 벡터는_pgvector_글자_형식으로_넘긴다() {
        assertThat(CouponEmbeddingRepository.toPgVector(new float[]{0.5f, -1.0f, 0.25f})).isEqualTo("[0.5,-1.0,0.25]");
    }

    private static EmbeddingClient clientFor(String baseUrl, Duration readTimeout) {
        EmbeddingProperties properties = new EmbeddingProperties(baseUrl, TOKEN, Duration.ofMillis(500), readTimeout,
                readTimeout, new EmbeddingProperties.Backfill(32, 10), new EmbeddingProperties.Search(0.35, 200));
        return new EmbeddingClient(properties, RestClient.builder());
    }
}
