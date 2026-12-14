package com.couponrush.search.embedding;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * embedding-service(Python, E1) HTTP 호출. 실패는 모두 {@link EmbeddingUnavailableException} 하나로 — 부르는 쪽은 "이번엔 못 만듦"만 알면 된다.
 * 응답이 요청과 맞는지(개수·크기)도 여기서 확인한다 — 틀린 벡터를 저장하지 않게.
 */
@Component
public class EmbeddingClient {

    static final String TOKEN_HEADER = "X-Internal-Token";

    private final RestClient restClient;        // 쿠폰 글·모델 정보 (뒤에서 도는 일, readTimeout)
    private final RestClient queryRestClient;   // 검색어 (사람이 기다림, queryTimeout — E3)

    public EmbeddingClient(EmbeddingProperties properties, RestClient.Builder builder) {
        this.restClient = restClient(properties, builder, properties.readTimeout());
        this.queryRestClient = restClient(properties, builder, properties.queryTimeout());
    }

    private static RestClient restClient(EmbeddingProperties properties, RestClient.Builder builder, Duration readTimeout) {
        // HTTP/1.1 고정: JDK 기본(HTTP/2)은 평문 http 에서도 h2c 업그레이드를 시도해 본문 있는 POST 가 끊길 수 있다 (WireMock 에서 RST_STREAM).
        // uvicorn 은 h2c 를 지원하지 않으니 시도할 이유도 없다
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return builder.clone()
                .baseUrl(properties.baseUrl())
                .requestFactory(factory)
                .defaultHeader(TOKEN_HEADER, properties.token())
                .build();
    }

    /** 지금 모델 — 저장된 벡터의 model 과 다르면 다시 계산한다 */
    public ModelInfo info() {
        ModelInfo info = call(() -> restClient.get().uri("/internal/info").retrieve().body(ModelInfo.class));
        if (info == null || info.model() == null || info.dim() <= 0) {
            throw new EmbeddingUnavailableException("모델 정보 응답이 올바르지 않습니다");
        }
        return info;
    }

    /** 쿠폰 글(kind=passage) → 벡터. texts 는 1~32개 (embedding-service 제한) */
    public Embeddings embedPassages(List<String> texts) {
        return embed(restClient, texts, "passage");
    }

    /** 검색어(kind=query) → 벡터 하나 (E3). 응답 대기는 queryTimeout */
    public QueryEmbedding embedQuery(String text) {
        Embeddings result = embed(queryRestClient, List.of(text), "query");
        return new QueryEmbedding(result.model(), result.dim(), result.vectors().getFirst());
    }

    private static Embeddings embed(RestClient client, List<String> texts, String kind) {
        EmbeddingResponse res = call(() -> client.post().uri("/internal/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("texts", texts, "kind", kind))
                .retrieve()
                .body(EmbeddingResponse.class));
        if (res == null || res.model() == null || res.vectors() == null || res.vectors().size() != texts.size()) {
            throw new EmbeddingUnavailableException("임베딩 응답 개수가 요청과 다릅니다");
        }
        for (float[] v : res.vectors()) {
            if (v == null || v.length != res.dim()) {
                throw new EmbeddingUnavailableException("임베딩 응답 크기가 dim 과 다릅니다");
            }
        }
        return new Embeddings(res.model(), res.dim(), res.vectors());
    }

    private static <T> T call(java.util.function.Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientException e) {   // 연결 실패·시간 초과·4xx·5xx·응답 형식 오류
            throw new EmbeddingUnavailableException(e.getMessage(), e);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelInfo(String model, int dim) {
    }

    public record Embeddings(String model, int dim, List<float[]> vectors) {
    }

    public record QueryEmbedding(String model, int dim, float[] vector) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record EmbeddingResponse(String model, int dim, List<float[]> vectors) {
    }
}
