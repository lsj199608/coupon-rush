package com.couponrush.llmservice.processing;

import com.couponrush.llm.contract.LlmFailureReason;
import com.couponrush.llm.contract.LlmRequestMessage;
import com.couponrush.llm.contract.LlmRequestType;
import com.couponrush.llm.contract.LlmResultMessage;
import com.couponrush.llm.contract.LlmResultStatus;
import com.couponrush.llm.contract.LlmTopics;
import com.couponrush.llmservice.LlmServiceProperties;
import com.couponrush.llmservice.chatbot.ChatbotCompletion;
import com.couponrush.llmservice.chatbot.ChatbotResponder;
import com.couponrush.llmservice.client.LlmCallException;
import com.couponrush.llmservice.client.LlmClient;
import com.couponrush.llmservice.client.KstDates;
import com.couponrush.llmservice.client.LlmCompletion;
import com.couponrush.llmservice.client.LlmSearchCompletion;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * 요청 하나를 처리해 결과 메시지를 만든다 (발행은 컨슈머가). 순서:
 * <ol>
 *   <li>모르는 스키마 버전 → 건너뜀 (결과 없음 → coupon-api 가 마감 후 TIMEOUT)</li>
 *   <li>이미 처리한 요청 → 저장해 둔 결과를 그대로 (LLM 호출 0회)</li>
 *   <li>마감이 지났음 → 건너뜀. 기다리는 사람이 없는데 비용을 쓰지 않는다 (llm-service 가 밀렸다 복구된 경우 등)</li>
 *   <li>다른 스레드가 처리 중 → 건너뜀</li>
 *   <li>LLM 호출 → COMPLETED / FAILED 결과를 Redis 에 저장한 뒤 반환 (발행 실패로 재처리돼도 2번에서 끝난다)</li>
 * </ol>
 * LLM 실패는 예외로 올리지 않고 FAILED 결과로 바꾼다 — 예외로 두면 Kafka 가 재시도하면서 LLM 을 또 부른다.
 */
@Component
public class LlmRequestProcessor {

    private static final Logger log = LoggerFactory.getLogger(LlmRequestProcessor.class);
    private static final Duration INFLIGHT_MARGIN = Duration.ofSeconds(60);

    /** 처리 결과 종류 (테스트·로그용) */
    public enum Outcome {
        GENERATED, CACHED, BUDGET_REJECTED, REPLAYED, SKIPPED_EXPIRED, SKIPPED_UNSUPPORTED_VERSION, SKIPPED_IN_PROGRESS
    }

    public record Processed(Outcome outcome, Optional<LlmResultMessage> result) {
        static Processed skipped(Outcome outcome) {
            return new Processed(outcome, Optional.empty());
        }
    }

    private final LlmClient client;
    private final ChatbotResponder chatbotResponder;
    private final ProcessedRequestStore store;
    private final ResponseCache cache;
    private final UsageLedger usage;
    private final ObjectMapper objectMapper;
    private final LlmServiceProperties properties;
    private final LlmMetrics metrics;
    private final Clock clock;

    public LlmRequestProcessor(LlmClient client, ChatbotResponder chatbotResponder, ProcessedRequestStore store,
                               ResponseCache cache, UsageLedger usage,
                               ObjectMapper objectMapper, LlmServiceProperties properties, LlmMetrics metrics, Clock clock) {
        this.client = client;
        this.chatbotResponder = chatbotResponder;
        this.store = store;
        this.cache = cache;
        this.usage = usage;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    /**
     * 처리 + 10-3b 지표: 어느 길로 끝나든 요청 하나에 처리 결과 1건을 센다 (아래 processOnce 의 return 이 여러 곳이라 바깥에서 한 번에).
     * 예외로 끝나면(Redis 장애 등 → Kafka 재시도) 세지 않는다 — 재시도가 결국 처리하면 그때 1건이 된다.
     */
    public Processed process(LlmRequestMessage request) {
        Processed processed = processOnce(request);
        metrics.processed(request.type(), metricOutcome(processed),
                processed.result().map(LlmResultMessage::failureReason).orElse(null));
        return processed;
    }

    /** 처리기 결과 → 지표 결과. GENERATED 는 LLM 결과가 완료인지 실패인지로 나눈다 */
    private static LlmMetrics.Outcome metricOutcome(Processed processed) {
        return switch (processed.outcome()) {
            case GENERATED -> processed.result().map(LlmResultMessage::status).orElse(LlmResultStatus.FAILED) == LlmResultStatus.COMPLETED
                    ? LlmMetrics.Outcome.COMPLETED : LlmMetrics.Outcome.FAILED;
            case CACHED -> LlmMetrics.Outcome.CACHED;
            case BUDGET_REJECTED -> LlmMetrics.Outcome.BUDGET_REJECTED;
            case REPLAYED -> LlmMetrics.Outcome.REPLAYED;
            case SKIPPED_EXPIRED -> LlmMetrics.Outcome.SKIPPED_EXPIRED;
            case SKIPPED_IN_PROGRESS -> LlmMetrics.Outcome.SKIPPED_IN_PROGRESS;
            case SKIPPED_UNSUPPORTED_VERSION -> LlmMetrics.Outcome.SKIPPED_UNSUPPORTED_VERSION;
        };
    }

    private Processed processOnce(LlmRequestMessage request) {
        if (!LlmTopics.isSupported(request.schemaVersion())) {
            log.warn("지원하지 않는 요청 버전 — 건너뜀: requestId={}, schemaVersion={}", request.requestId(), request.schemaVersion());
            return Processed.skipped(Outcome.SKIPPED_UNSUPPORTED_VERSION);
        }

        Optional<String> done = store.findResult(request.requestId());
        if (done.isPresent()) {
            log.info("이미 처리한 요청 — 결과만 다시 보냄: requestId={}", request.requestId());
            return new Processed(Outcome.REPLAYED, Optional.of(fromJson(done.get())));
        }

        Instant now = clock.instant();
        if (request.isExpired(now)) {
            log.info("마감이 지난 요청 — LLM 호출 안 함: requestId={}, deadline={}", request.requestId(), request.deadline());
            return Processed.skipped(Outcome.SKIPPED_EXPIRED);
        }

        if (!store.tryMarkInflight(request.requestId(), Duration.between(now, request.deadline()).plus(INFLIGHT_MARGIN))) {
            log.warn("다른 작업자가 처리 중 — 건너뜀: requestId={}", request.requestId());
            return Processed.skipped(Outcome.SKIPPED_IN_PROGRESS);
        }
        try {
            Processed processed = cachedOrBudgetedOrGenerated(request, now);
            processed.result().ifPresent(result ->
                    store.saveResult(request.requestId(), toJson(result), properties.resultRetention()));
            return processed;
        } finally {
            store.clearInflight(request.requestId());
        }
    }

    /**
     * ⑤ 응답 캐시 (regenerate 가 아니면) → ⑥ 일일 예산 → ⑦ LLM 호출 → 사용량 기록 → 성공이면 캐시 저장.
     * 캐시를 예산보다 먼저 보는 이유: 캐시 응답은 비용이 0이라 예산을 다 써도 줄 수 있다.
     * (단 이미 소진된 뒤의 새 요청은 coupon-api LlmBudgetGuard 가 접수 단계에서 먼저 막는다 — 여기 오는 것은 접수 후 소진된 경우)
     * <p>
     * 챗봇(CHATBOT)은 캐시를 읽지도 쓰지도 않는다 — 답이 지난 대화와 "내 쿠폰"처럼 사람·시점마다 다른 조회 결과에 기대서,
     * 같은 문장이라도 다른 사람에게 같은 답을 주면 남의 정보가 샐 수 있다.
     */
    private Processed cachedOrBudgetedOrGenerated(LlmRequestMessage request, Instant now) {
        boolean cacheable = request.type() != LlmRequestType.CHATBOT;
        String cacheKey = cacheable ? cacheKey(request) : null;

        if (cacheable && !request.regenerate()) {
            Optional<LlmResultMessage> cached = cache.find(cacheKey)
                    .flatMap(entry -> fromCache(request, entry, now));
            if (cached.isPresent()) {
                usage.recordCacheHit(now);
                log.info("응답 캐시 사용 — LLM 호출 안 함: requestId={}, type={}", request.requestId(), request.type());
                return new Processed(Outcome.CACHED, cached);
            }
        }

        if (!usage.hasRemaining(now)) {
            usage.recordBudgetRejection(now);
            log.warn("일일 토큰 예산 소진 — LLM 호출 안 함: requestId={}, used={}/{}",
                    request.requestId(), usage.usedTokens(now), usage.dailyBudget());
            return new Processed(Outcome.BUDGET_REJECTED, Optional.of(LlmResultMessage.failed(request.requestId(),
                    LlmFailureReason.BUDGET_EXCEEDED, null, 0, 0, elapsedMillis(now), clock.instant())));
        }

        LlmResultMessage result = generate(request, now);
        // 10-3b: 실제로 부른 호출만 토큰·시간을 센다 (캐시·예산 거절은 위에서 이미 반환 — 호출이 없음)
        metrics.called(request.type(), result, Duration.between(now, clock.instant()));
        if (result.totalTokens() > 0) {
            usage.recordCall(now, result.inputTokens(), result.outputTokens());
        }
        if (cacheable && result.status() == LlmResultStatus.COMPLETED) {
            cache.save(cacheKey, new ResponseCache.Entry(result.candidates(), result.searchFilter(), result.model()));
        }
        return new Processed(Outcome.GENERATED, Optional.of(result));
    }

    /**
     * 기능마다 "같은 출력을 낼 조건"이 다르다. 검색은 "이번 주" 같은 상대 날짜가 있어서 <b>기준 날짜</b>까지 키에 넣는다
     * (어제 캐시한 "이번 주" 조건을 오늘 다른 주에 쓰면 틀린다). 기준 날짜는 처리 시각이 아니라 접수 시각(requestedAt)의 한국 날짜.
     */
    private String cacheKey(LlmRequestMessage request) {
        return switch (request.type()) {
            case EVENT_COPY -> ResponseCache.key(client.cacheIdentity(LlmRequestType.EVENT_COPY), request.eventCopy());
            case EVENT_SEARCH -> ResponseCache.key(client.cacheIdentity(LlmRequestType.EVENT_SEARCH), request.eventSearch(),
                    KstDates.dateOf(request.requestedAt()));
            case CHATBOT -> throw new IllegalStateException("챗봇 요청은 캐시하지 않는다");
        };
    }

    /** 캐시 값 → 결과 메시지. 형식이 맞지 않는 값(예전 형식·손상)은 캐시가 없는 것으로 본다 — 실패로 끝내지 않고 새로 생성 */
    private Optional<LlmResultMessage> fromCache(LlmRequestMessage request, ResponseCache.Entry entry, Instant now) {
        try {
            return Optional.of(switch (request.type()) {
                case EVENT_COPY -> LlmResultMessage.completed(request.requestId(), entry.candidates(), entry.model(),
                        0, 0, true, elapsedMillis(now), clock.instant());
                case EVENT_SEARCH -> LlmResultMessage.searchCompleted(request.requestId(), entry.searchFilter(), entry.model(),
                        0, 0, true, elapsedMillis(now), clock.instant());
                case CHATBOT -> throw new IllegalStateException("챗봇 요청은 캐시하지 않는다");
            });
        } catch (RuntimeException e) {
            log.warn("캐시 값을 쓸 수 없음 — 새로 생성: requestId={}, type={}, reason={}",
                    request.requestId(), request.type(), e.getMessage());
            return Optional.empty();
        }
    }

    private LlmResultMessage generate(LlmRequestMessage request, Instant startedAt) {
        try {
            return switch (request.type()) {
                case EVENT_COPY -> {
                    LlmCompletion c = client.generateEventCopy(request.eventCopy());
                    yield LlmResultMessage.completed(request.requestId(), c.candidates(), c.model(),
                            c.inputTokens(), c.outputTokens(), false, elapsedMillis(startedAt), clock.instant());
                }
                case EVENT_SEARCH -> {
                    LlmSearchCompletion c = client.extractSearchFilter(request.eventSearch(), KstDates.dateOf(request.requestedAt()));
                    yield LlmResultMessage.searchCompleted(request.requestId(), c.filter(), c.model(),
                            c.inputTokens(), c.outputTokens(), false, elapsedMillis(startedAt), clock.instant());
                }
                case CHATBOT -> {
                    ChatbotCompletion c = chatbotResponder.answer(request.requestedBy(), request.chatbot(), request.requestedAt(), request.deadline());
                    yield LlmResultMessage.chatbotCompleted(request.requestId(), c.reply(), c.model(),
                            c.inputTokens(), c.outputTokens(), elapsedMillis(startedAt), clock.instant());
                }
            };
        } catch (LlmCallException e) {
            log.warn("LLM 호출 실패: requestId={}, reason={}, message={}", request.requestId(), e.getReason(), e.getMessage());
            return LlmResultMessage.failed(request.requestId(), e.getReason(), e.getModel(),
                    e.getInputTokens(), e.getOutputTokens(), elapsedMillis(startedAt), clock.instant());
        } catch (RuntimeException e) {
            // 예상 못 한 오류(버그 포함)도 FAILED 로 끝낸다 — 예외를 올리면 Kafka 재시도로 LLM 을 반복 호출하게 된다
            log.error("LLM 호출 중 예상하지 못한 오류: requestId={}", request.requestId(), e);
            return LlmResultMessage.failed(request.requestId(), LlmFailureReason.LLM_UNAVAILABLE, null, 0, 0,
                    elapsedMillis(startedAt), clock.instant());
        }
    }

    private long elapsedMillis(Instant startedAt) {
        return Math.max(0, Duration.between(startedAt, clock.instant()).toMillis());
    }

    private String toJson(LlmResultMessage result) {
        try {
            return objectMapper.writeValueAsString(result);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("결과 직렬화 실패: requestId=" + result.requestId(), e);
        }
    }

    private LlmResultMessage fromJson(String json) {
        try {
            return objectMapper.readValue(json, LlmResultMessage.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 결과를 읽을 수 없음", e);
        }
    }
}
