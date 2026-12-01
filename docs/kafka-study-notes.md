# Kafka 정리 (이 프로젝트 기준)

LLM 요청 흐름(coupon-api ↔ llm-service)을 따라가며 정리한 Kafka 개념 메모. 코드 위치는 2026-12-01 기준.

## 1. 기본 개념

| 용어 | 뜻 | 이 프로젝트 예 |
|---|---|---|
| **토픽** | 메시지를 넣는 우체통 | `llm-requests`, `llm-chatbot-requests`, `llm-results` |
| **파티션** | 토픽을 나눈 칸. 칸 안에서는 순서가 지켜짐 | 토픽마다 3개 (`KAFKA_TOPIC_PARTITIONS`, 기본 3) |
| **오프셋** | 칸 안의 메시지 번호 | 0, 1, 2, … |
| **컨슈머 그룹** | 같은 일을 나눠 하는 일꾼 팀 이름 | `@KafkaListener(groupId = "llm-service")` |
| **오프셋 커밋** | "이 그룹은 여기까지 처리 끝" 책갈피 저장 | 처리가 끝난 뒤 한 건씩 |

파티션 수는 앱이 기동할 때 `NewTopic` Bean으로 정한다 — coupon-api `llm/LlmKafkaConfig`, llm-service `processing/LlmServiceKafkaConfig`
(둘 다 같은 토픽을 선언, 이미 있으면 아무것도 안 함). 값은 `application.yml`의 `app.kafka.topic.partitions: ${KAFKA_TOPIC_PARTITIONS:3}`.
파티션은 **늘리기만** 가능하다(줄이려면 토픽 재생성).

## 2. 보내고 받는 방식

- **보내는 쪽은 받는 쪽을 직접 부르지 않는다.** 토픽에 넣기만 한다(`kafkaTemplate.send`). coupon-api는 llm-service 주소를 모르고, llm-service는 공개 포트가 없다.
- **받는 쪽이 가져간다(pull).** `@KafkaListener` 메소드는 앱 기동 때 컨슈머 스레드가 만들어지고, 스레드가 계속 `poll`하다가
  메시지가 오면 Spring이 그 메소드를 대신 호출한다 → 코드에 "호출하는 곳"이 보이지 않는다.
- **어느 메소드가 받을지는 토픽으로 정해진다** (메시지 내용으로 고르지 않음).

```java
// libs/llm-contract LlmTopics — 보내는 쪽이 토픽을 고른다
public static String requestTopicOf(LlmRequestType type) {
    return type == LlmRequestType.CHATBOT ? CHATBOT_REQUESTS : REQUESTS;
}

// llm-service LlmRequestConsumer — 메소드마다 구독하는 토픽이 다르다
@KafkaListener(topics = "llm-requests",         groupId = "llm-service")         void consume(...)
@KafkaListener(topics = "llm-chatbot-requests", groupId = "llm-service-chatbot") void consumeChatbot(...)
```

```
문구 생성(EVENT_COPY) ─┐
자연어 검색(EVENT_SEARCH)┴─ send("llm-requests")         ──▶ consume()        만 받음
챗봇(CHATBOT)         ─── send("llm-chatbot-requests") ──▶ consumeChatbot() 만 받음
```

두 메소드 모두 같은 `LlmRequestProcessor.process()`를 부르고, 그 안에서 메시지의 `type`으로 기능을 나눈다.
토픽 분리 = **어느 스레드 묶음이 처리할지**, type 분기 = **무슨 일을 할지**.

- `send(...).get(5초)`(coupon-api `LlmRequestService.publish`)는 **브로커에 저장됐는지까지만** 동기로 기다린다(보통 몇 ms).
  LLM 처리는 기다리지 않는다. 저장이 실패하면 그 자리에서 503을 줄 수 있어서 기다린다(안 기다리면 사라진 요청을 60초 뒤 타임아웃으로야 앎).

## 3. 그룹 규칙 (Kafka 기본 동작)

| 토픽 | 그룹 | 동작 |
|---|---|---|
| 같음 | **같음** | **작업 큐** — 팀 안에서 나눠 받음, 메시지 하나는 한 명만 |
| 같음 | **다름** | **pub/sub** — 그룹마다 각자 다 받음 |
| 다름 | 상관없음 | 서로 다른 메시지 |

- 이유: Kafka는 읽은 메시지를 지우지 않고(보관 기간 동안 남김) **그룹마다 책갈피(오프셋)를 따로** 둔다.
- 그룹은 미리 만드는 게 아니라 처음 붙을 때 생긴다. 메소드(리스너) 하나에 그룹 이름 하나.
- 같은 코드를 서버 여러 대에 띄우면 그룹 이름이 같아 **한 팀** → 중복 처리 없음. "한 번만 해야 하는 일"은 반드시 같은 그룹 이름(그래서 상수로 고정).
  서버마다 그룹 이름을 다르게 주면 같은 요청을 서버 수만큼 처리한다(LLM 비용 N배).
- 다른 그룹 예(가상): `coupon-issue-requests`를 발급 컨슈머(`coupon-issue-consumer`)와 알림 서비스(`notification`)가 함께 구독하면 메시지 하나를 둘 다 받는다.
- 지금 LLM 흐름은 토픽마다 그룹이 하나뿐 → **작업 큐로만** 쓰고 있다.

| 이 흐름의 토픽 | 그룹 | 리스너 |
|---|---|---|
| `llm-requests` | `llm-service` | llm-service `LlmRequestConsumer.consume` |
| `llm-chatbot-requests` | `llm-service-chatbot` | llm-service `LlmRequestConsumer.consumeChatbot` |
| `llm-results` | `coupon-api-llm-results` | coupon-api `LlmResultConsumer` |

다른 도구와 비교:
- **Redis pub/sub**(채팅 D3 서버 간 전달): 그룹 없음 → 구독자 모두 받음, 저장 안 함(그 순간 끊겨 있으면 못 받음).
- **RabbitMQ**: 기본은 큐 하나를 나눠 받는 작업 큐, pub/sub은 exchange로 큐를 여러 개 만들어 복사.
- **Kafka**: 메시지를 남겨 두고 그룹별 책갈피 → 둘 다를 그룹 이름 하나로.

## 4. 스레드와 파티션

- `concurrency = 2` → 그 리스너에 컨슈머 스레드 2개.
  llm-service = `consume` 2 + `consumeChatbot` 2 = **4개**, coupon-api 결과 컨슈머 = 1개.
- **파티션 하나는 그룹 안에서 스레드 하나만** 읽는다 → 스레드가 파티션 수보다 많으면 남는 스레드는 논다.
- 요청 쪽을 2개씩 둔 이유:
  - 긴 LLM 호출 하나가 다른 요청을 막지 않게 (1개면 20초짜리 문구 생성 뒤에 검색이 밀려 15초 마감 → FALLBACK)
  - 이 수 = **동시 LLM 호출 상한** (비용·제공자 한도를 구조로 묶음)
- 챗봇 토픽을 따로 둔 이유(벌크헤드): 챗봇 스레드가 `search_events` 도구로 만든 검색 요청(`llm-requests`)의 결과를 기다린다.
  같은 스레드면 자기가 기다리는 검색을 처리할 스레드가 없어 검색이 항상 마감 → 최소 구성도 1 + 1.
- 결과 쪽은 DB UPDATE 한 번이라 1개로 충분.

## 5. 대규모일 때 (예: 100만 명)

- 필요한 동시 처리 수 = **초당 요청 × 처리 시간** (리틀의 법칙). 예: 280건/s × 3초 ≈ 840.
  "스레드 몇 개"는 정해진 숫자가 아니라 이 계산으로 거꾸로 정한다.
- 스레드보다 **서버(Pod) 수**로 늘린다(Kafka lag 기준 자동 확장, 예: KEDA). 단 **파티션 수가 상한**이라 파티션도 함께 늘려야 한다.
- 기다리는 시간이 대부분이라 큰 곳은 꺼내는 스레드는 적게, 호출은 비동기·가상 스레드로 넘긴다(대신 오프셋 커밋을 직접 관리).
- 진짜 한계는 **LLM 제공자 한도와 비용** → 동시 호출 수를 일부러 묶고, 호출 자체를 줄인다:
  캐시 ✅, 사람당 횟수 제한 ✅, 일일 예산 ✅, **AI 없이도 동작(검색 FALLBACK)** ✅ / 작은 모델·Batch API·여러 제공자 ❌.
- 이 프로젝트에서 100만 명이 몰리는 곳은 선착순 발급인데, 발급 경로에는 LLM이 없다 → LLM이 모자라도 핵심은 그대로 동작.

## 6. 오프셋 커밋

- 커밋 = **책갈피 저장**(초기화 아님). "여기까지 읽은 것 확정" — DB 커밋과 같은 뜻.
- 설정 (`application.yml`, 두 서비스 모두):

```yaml
spring.kafka.consumer.enable-auto-commit: false   # 클라이언트가 시간마다 알아서 커밋하는 기능 끔
spring.kafka.listener.ack-mode: record            # Spring이 메시지 한 건 처리가 끝날 때마다 커밋
```

```
① poll로 3번 메시지 꺼냄
② consume(record) — LLM 호출 → llm-results 발행 + 브로커 확인
③ 메소드가 예외 없이 끝남
④ Spring이 커밋 → 다음은 4번
   (예외로 끝나면 커밋 안 함 → 같은 메시지 다시 처리 = 재시도)
```

- 자동 커밋을 끈 이유: 자동 커밋은 처리 완료와 무관하게 "꺼낸 데까지" 커밋 → 처리 중 서버가 죽으면 **메시지 유실**.
- 대가: ② 끝 ~ ④ 직전에 죽으면 **두 번 받을 수 있다** → `llm:done:{requestId}` 처리 기록을 먼저 보고 LLM을 다시 부르지 않음(멱등).
  **"잃지 않기"는 커밋 시점으로, "두 번 하지 않기"는 처리 기록으로.**
- **처음부터 다시 읽는** 경우:
  - 처음 보는 그룹(커밋된 책갈피 없음) → `auto-offset-reset: earliest`(맨 처음부터). `latest`면 지금 이후만
  - 책갈피가 가리키는 메시지가 보관 기간이 지나 지워졌을 때도 같은 규칙
  - 사람이 `kafka-consumer-groups.sh --reset-offsets`로 직접 옮길 때(그룹 컨슈머가 모두 꺼져 있어야 함)
  - 재시작·Pod 교체는 초기화가 아니다 — 같은 그룹 이름으로 붙어 책갈피 다음부터 이어 읽음

## 7. LLM 요청 전체 흐름

```
화면 [문구 생성] → coupon-api POST /api/admin/llm/event-copy (LlmAdminController → LlmRequestService)
  → 예산(LlmBudgetGuard)·한도(LlmRateLimiter) → DB llm_requests PENDING → send("llm-requests") + 저장 확인 → 202
llm-service consume() (그룹 llm-service) → LlmRequestProcessor: 중복(llm:done)·마감·처리 중·캐시·예산 → LLM(fake/Anthropic)
  → send("llm-results") + 확인 → 커밋
coupon-api LlmResultConsumer (그룹 coupon-api-llm-results) → LlmResultHandler: UPDATE ... WHERE status='PENDING' → 커밋
화면 → 2초마다 GET /api/admin/llm/requests/{id} → 결과 표시 (마감 지나면 TIMEOUT)
```

llm-service가 꺼져 있으면 메시지는 Kafka에 쌓여 기다린다. 화면은 60초 뒤 TIMEOUT, 그동안 쿠폰 기능은 정상.
다시 켜면 책갈피 다음부터 꺼내고, 마감이 지난 것은 LLM 없이 건너뛴다.

## 8. 확인 명령 (compose)

```
# 토픽 파티션 수
docker exec coupon-rush-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic llm-requests

# 그룹 책갈피 — CURRENT-OFFSET = 커밋된 위치, LOG-END-OFFSET = 마지막 메시지, LAG = 아직 처리 안 된 개수
docker exec coupon-rush-kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group llm-service
```
