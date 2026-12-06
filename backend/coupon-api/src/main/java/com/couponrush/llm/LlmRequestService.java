package com.couponrush.llm;

import com.couponrush.global.error.BusinessException;
import com.couponrush.global.error.ErrorCode;
import com.couponrush.llm.contract.ChatbotInput;
import com.couponrush.llm.contract.ChatbotReply;
import com.couponrush.llm.contract.EventCopyCandidate;
import com.couponrush.llm.contract.EventCopyInput;
import com.couponrush.llm.contract.EventSearchFilter;
import com.couponrush.llm.contract.EventSearchInput;
import com.couponrush.llm.contract.LlmFailureReason;
import com.couponrush.llm.contract.LlmRequestMessage;
import com.couponrush.llm.contract.LlmRequestType;
import com.couponrush.llm.contract.LlmTopics;
import com.couponrush.llm.dto.LlmRequestAcceptedResponse;
import com.couponrush.llm.dto.LlmRequestResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * [LLM 요청 — coupon-api 쪽] 한도 확인 → llm_requests PENDING 저장 → llm-requests 발행 → 202.
 * LLM 은 여기서 부르지 않는다 (llm-service 담당). 발급 경로(coupon 패키지)와 코드를 공유하지 않는다.
 * <p>
 * 순서가 중요하다:
 * <ol>
 *   <li>오늘 토큰 예산이 이미 소진됐거나(LlmBudgetGuard) 사용자 한도 초과면 아무것도 만들지 않고 429</li>
 *   <li>PENDING 행을 <b>먼저 커밋</b> — 발행 후에 저장하면 결과가 행보다 먼저 도착해 조건부 UPDATE 가 0행이 되고 결과를 잃는다</li>
 *   <li>발행 후 브로커 ack 대기. 실패하면 FAILED(PUBLISH_FAILED) + 503</li>
 * </ol>
 * 이 메서드들은 @Transactional 이 아니다 — 각 저장·UPDATE 가 바로 커밋되어야 하고, 조회도 매번 DB 의 최신 상태를 읽어야 한다.
 */
@Service
public class LlmRequestService {

    private static final Logger log = LoggerFactory.getLogger(LlmRequestService.class);

    /** 비로그인 검색의 requestedBy (회원 ID 는 1부터 — IDENTITY). requested_by 는 FK 없는 감사 기록이라 0 을 넣을 수 있다 */
    public static final long ANONYMOUS = 0L;
    private static final TypeReference<List<EventCopyCandidate>> CANDIDATES = new TypeReference<>() {
    };

    private final LlmRequestRepository repository;
    private final LlmRateLimiter rateLimiter;
    private final LlmBudgetGuard budgetGuard;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final LlmProperties properties;
    private final LlmRequestMetrics metrics;   // 10-3b: 접수 거절·끝난 상태 수
    private final Clock clock;

    public LlmRequestService(LlmRequestRepository repository, LlmRateLimiter rateLimiter, LlmBudgetGuard budgetGuard,
                             KafkaTemplate<String, String> kafkaTemplate, ObjectMapper objectMapper,
                             LlmProperties properties, LlmRequestMetrics metrics, Clock clock) {
        this.repository = repository;
        this.rateLimiter = rateLimiter;
        this.budgetGuard = budgetGuard;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    public LlmRequestAcceptedResponse requestEventCopy(Long userId, EventCopyInput input, boolean regenerate) {
        // PostgreSQL TIMESTAMP 는 마이크로초까지 (Windows 시계는 100ns). 잘라 두지 않으면 메시지의 deadline 과 DB 의 deadline_at 이 미세하게 달라진다
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        admit(LlmRequestType.EVENT_COPY, () -> {
            budgetGuard.checkRemaining(now);      // 예산 소진이면 한도 횟수를 쓰기 전에 거절
            rateLimiter.acquire(userId, now);
        });

        UUID requestId = UUID.randomUUID();
        Instant deadline = now.plus(properties.requestTimeout());
        LlmRequestMessage message = LlmRequestMessage.eventCopy(requestId, userId, now, deadline, regenerate, input);

        repository.save(LlmRequest.pending(requestId, LlmRequestType.EVENT_COPY, userId, toJson(input), now, deadline));
        publish(message);
        return LlmRequestAcceptedResponse.pending(requestId, deadline);
    }

    /**
     * 자연어 검색 요청 (공개). 순서는 문구 생성과 같다: 예산 → 한도 → PENDING 커밋 → 발행.
     * 거절은 문구 생성과 같은 BusinessException 으로 던진다 — 에러로 응답할지 키워드 검색으로 대신할지는 호출하는 쪽(검색 서비스)이 정한다.
     *
     * @param requestedBy 회원 ID, 비로그인이면 {@link #ANONYMOUS}
     * @param rateSubject 한도를 세는 주체 ("user:{id}" / "ip:{주소}")
     */
    public LlmRequestAcceptedResponse requestEventSearch(long requestedBy, String rateSubject, EventSearchInput input) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        admit(LlmRequestType.EVENT_SEARCH, () -> {
            budgetGuard.checkRemaining(now);
            rateLimiter.acquireSearch(rateSubject, now);
        });

        UUID requestId = UUID.randomUUID();
        Instant deadline = now.plus(properties.search().requestTimeout());
        LlmRequestMessage message = LlmRequestMessage.eventSearch(requestId, requestedBy, now, deadline, input);

        repository.save(LlmRequest.pending(requestId, LlmRequestType.EVENT_SEARCH, requestedBy, toJson(input), now, deadline));
        publish(message);
        return LlmRequestAcceptedResponse.pending(requestId, deadline);
    }

    /**
     * 챗봇 질문의 <b>접수 준비</b>: 예산 → 한도 → PENDING 저장까지만 하고 발행하지 않는다 (발행은 {@link #publish}).
     * 둘을 나눈 이유: 챗봇은 PENDING 행과 대화 턴(chatbot_turns)을 <b>한 트랜잭션으로</b> 저장해야 하고, 발행은 그 커밋 뒤여야 한다
     * (커밋 전에 발행하면 결과가 행보다 먼저 와서 버려진다 — 이 클래스의 순서 규칙과 같은 이유).
     * 그래서 이 메서드는 호출하는 쪽의 트랜잭션 안에서 불러야 한다 (저장이 그 트랜잭션에 참여한다).
     * 한도·예산 거절은 문구 생성과 같은 BusinessException 이다 — 챗봇용 에러 코드로 바꾸는 것은 호출하는 쪽.
     */
    public LlmRequestMessage prepareChatbot(long userId, ChatbotInput input) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        admit(LlmRequestType.CHATBOT, () -> {
            budgetGuard.checkRemaining(now);
            rateLimiter.acquireChatbot(userId, now);
        });

        UUID requestId = UUID.randomUUID();
        Instant deadline = now.plus(properties.chatbot().requestTimeout());
        LlmRequestMessage message = LlmRequestMessage.chatbot(requestId, userId, now, deadline, input);
        repository.save(LlmRequest.pending(requestId, LlmRequestType.CHATBOT, userId, toJson(input), now, deadline));
        return message;
    }

    /**
     * 챗봇 요청들을 한 번에 읽는다 (대화방의 턴 목록). 마감이 지난 PENDING 은 이 자리에서 TIMEOUT 으로 확정한 뒤의 상태를 준다.
     * 소유자 확인은 하지 않는다 — 대화방 소유자를 확인한 호출자(ChatbotService)가 그 방의 요청 ID 만 넘긴다.
     */
    public Map<UUID, LlmRequest> getChatbotRequests(Collection<UUID> requestIds) {
        Instant now = clock.instant();
        Map<UUID, LlmRequest> found = repository.findAllById(requestIds).stream()
                .filter(request -> request.getType() == LlmRequestType.CHATBOT)
                .collect(Collectors.toMap(LlmRequest::getRequestId, Function.identity()));
        found.replaceAll((id, request) -> request.isExpiredPending(now) && timeoutIfExpired(id, LlmRequestType.CHATBOT, now)
                ? repository.findById(id).orElseThrow()
                : request);
        return found;
    }

    /** COMPLETED 챗봇 요청의 답변 */
    public ChatbotReply chatbotReplyOf(LlmRequest request) {
        return readJson(request.getResult(), ChatbotReply.class, request);
    }

    /**
     * 검색 요청 조회. 소유자를 확인하지 않는다 — 결과는 공개 이벤트 목록이고, 추측할 수 없는 requestId(UUID)를 아는 것이 곧 권한이다.
     * (공개 경로라 토큰이 만료된 채로 와도 401 → refresh 가 일어나지 않으므로, 소유자 검사를 하면 본인 요청도 못 보게 된다)
     * 마감이 지난 PENDING 은 문구 생성과 같이 이 자리에서 TIMEOUT 으로 확정한다.
     */
    public LlmRequest getSearch(UUID requestId) {
        LlmRequest request = repository.findById(requestId)
                .filter(found -> found.getType() == LlmRequestType.EVENT_SEARCH)
                .orElseThrow(() -> new BusinessException(ErrorCode.EVENT_SEARCH_NOT_FOUND));
        if (request.isExpiredPending(clock.instant()) && timeoutIfExpired(requestId, LlmRequestType.EVENT_SEARCH, clock.instant())) {
            return repository.findById(requestId).orElseThrow();
        }
        return request;
    }

    /** COMPLETED 검색 요청의 조건 */
    public EventSearchFilter searchFilterOf(LlmRequest request) {
        return readJson(request.getResult(), EventSearchFilter.class, request);
    }

    /** 검색 요청의 원래 질문 (키워드 검색으로 대신할 때 쓴다) */
    public String searchQueryOf(LlmRequest request) {
        return readJson(request.getInput(), EventSearchInput.class, request).query();
    }

    /**
     * 본인 요청만 (남의 requestId 는 존재 여부도 숨긴다 → 404, 발급 요청 조회와 같은 규칙).
     * 마감이 지난 PENDING 은 이 자리에서 TIMEOUT 으로 확정한다 — 스케줄러(30초 주기)를 기다리면 화면이 그만큼 더 PENDING 을 본다.
     */
    public LlmRequestResponse get(UUID requestId, Long userId) {
        LlmRequest request = findOwned(requestId, userId);
        Instant now = clock.instant();
        if (request.isExpiredPending(now) && timeoutIfExpired(requestId, request.getType(), now)) {
            request = findOwned(requestId, userId);
        }
        return LlmRequestResponse.of(request, candidatesOf(request));
    }

    /**
     * 10-3b: 접수 검사(예산 → 한도). 거절이면 사유별로 세고 그대로 던진다 — 에러로 응답할지 키워드 검색으로 대신할지는 호출하는 쪽이 정한다
     */
    private void admit(LlmRequestType type, Runnable checks) {
        try {
            checks.run();
        } catch (BusinessException e) {
            metrics.rejected(type, e);
            throw e;
        }
    }

    /** 마감이 지났으면 그 자리에서 TIMEOUT — 실제로 바꾼 경우(1행)에만 지표 1건 (스케줄러와 겹쳐도 한쪽만 센다) */
    private boolean timeoutIfExpired(UUID requestId, LlmRequestType type, Instant now) {
        boolean changed = repository.timeoutIfExpired(requestId, now) == 1;
        if (changed) {
            metrics.failed(type, LlmFailureReason.TIMEOUT);
        }
        return changed;
    }

    private LlmRequest findOwned(UUID requestId, Long userId) {
        return repository.findById(requestId)
                .filter(request -> request.isRequestedBy(userId))
                .orElseThrow(() -> new BusinessException(ErrorCode.LLM_REQUEST_NOT_FOUND));
    }

    /**
     * llm-requests 발행 + 브로커 ack 대기. 실패하면 요청을 FAILED(PUBLISH_FAILED)로 남기고 LLM_REQUEST_UNAVAILABLE.
     * PENDING 행이 <b>커밋된 뒤에</b> 불러야 한다.
     */
    public void publish(LlmRequestMessage message) {
        try {
            kafkaTemplate.send(LlmTopics.requestTopicOf(message.type()), message.requestId().toString(), toJson(message))
                    .get(properties.publishTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw publishFailed(message, e);
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            throw publishFailed(message, e);
        }
    }

    /**
     * 타임아웃은 "실제로는 기록됐을 수도" 있다. 그러면 llm-service 가 처리해 결과를 보내지만,
     * 행이 이미 FAILED 라 조건부 UPDATE 가 0행 → 무시된다 (그 호출 비용은 나간다 — 드문 경우라 허용).
     */
    private BusinessException publishFailed(LlmRequestMessage message, Exception cause) {
        log.warn("LLM 요청 발행 실패: requestId={}", message.requestId(), cause);
        try {
            if (repository.fail(message.requestId(), LlmFailureReason.PUBLISH_FAILED.name(), null, 0, 0, clock.instant()) == 1) {
                metrics.failed(message.type(), LlmFailureReason.PUBLISH_FAILED);
            }
        } catch (RuntimeException e) {
            log.error("발행 실패 기록 실패: requestId={} (마감 후 TIMEOUT 으로 정리됨)", message.requestId(), e);
        }
        return new BusinessException(ErrorCode.LLM_REQUEST_UNAVAILABLE);
    }

    /** 후보는 문구 생성 요청에만 있다 (검색 요청의 result 는 검색 조건이라 후보로 읽으면 안 된다) */
    private List<EventCopyCandidate> candidatesOf(LlmRequest request) {
        if (request.getType() != LlmRequestType.EVENT_COPY
                || request.getStatus() != LlmRequestStatus.COMPLETED || request.getResult() == null) {
            return List.of();
        }
        try {
            return objectMapper.readValue(request.getResult(), CANDIDATES);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 LLM 결과를 읽을 수 없습니다: requestId=" + request.getRequestId(), e);
        }
    }

    private <T> T readJson(String json, Class<T> type, LlmRequest request) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 LLM 요청 값을 읽을 수 없습니다: requestId=" + request.getRequestId(), e);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("LLM 요청 직렬화 실패", e);
        }
    }
}
