package com.couponrush;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * 통합 테스트용 가짜 embedding-service (WireMock, 7단계 E2). 컨텍스트와 함께 한 번 뜨고 app.embedding.base-url 을 이 주소로 바꾼다.
 * <p>
 * 스텁이 없으면 404 → coupon-api 는 "임베딩 못 씀"으로 처리한다 (쿠폰을 만드는 다른 테스트는 영향 없음, WARN 로그만).
 * 벡터 응답은 {@link #TRANSFORMER} 를 붙인 스텁에서 요청 글 수만큼 만들어 준다 — 같은 글이면 같은 벡터.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FakeEmbeddingServer {

    public static final String TRANSFORMER = "fake-embedding";
    public static final String MODEL = "fake/ko-model@0000000";
    public static final int DIM = 768;

    @Bean(destroyMethod = "stop")
    WireMockServer embeddingWireMock() {
        WireMockServer server = new WireMockServer(options().dynamicPort().extensions(new VectorTransformer()));
        server.start();
        return server;
    }

    @Bean
    DynamicPropertyRegistrar embeddingBaseUrl(WireMockServer embeddingWireMock) {
        return registry -> registry.add("app.embedding.base-url", embeddingWireMock::baseUrl);
    }

    /** {"texts":[…]} → {"model","dim","vectors"} (글마다 결정적인 768개) */
    static class VectorTransformer implements ResponseDefinitionTransformerV2 {

        private static final ObjectMapper MAPPER = new ObjectMapper();

        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            try {
                JsonNode texts = MAPPER.readTree(serveEvent.getRequest().getBodyAsString()).get("texts");
                List<float[]> vectors = new ArrayList<>();
                texts.forEach(t -> vectors.add(vector(t.asText())));
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", MODEL);
                body.put("dim", DIM);
                body.put("vectors", vectors);
                return ResponseDefinition.okForJson(body);
            } catch (Exception e) {
                return new ResponseDefinition(400, e.getMessage());
            }
        }

        static float[] vector(String text) {
            float[] v = new float[DIM];
            int h = text.hashCode();
            for (int i = 0; i < DIM; i++) {
                v[i] = ((h >>> (i % 31)) & 0xFF) / 255f;
            }
            return v;
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public String getName() {
            return TRANSFORMER;
        }
    }
}
