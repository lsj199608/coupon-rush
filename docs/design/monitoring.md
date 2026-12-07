# 모니터링 (10단계) — Prometheus + Grafana + Alertmanager

관리 포트 지표, compose 모니터링, 업무 지표, 알림 규칙, 다음 작업 10-5 계획. 실행 방법은 README 2-5.

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## 진행 기록 (10-1 ~ 10-5)
- [ ] 10. 모니터링 — Prometheus + Grafana (2026-12-04 추가) ← 10-1~10-4 완료(compose), 남은 것 10-5. 제안 순서(한 번에 하나):
  - [x] 10-1) 앱 4개 지표 내보내기 (2026-12-05): micrometer-registry-prometheus(runtimeOnly) + /actuator/prometheus 를 **관리 포트**에만 —
        서비스 포트 + 1000(coupon-api 9080, llm-service 9081, mcp-server 9082, web-chat-service 9083). 게이트웨이·Service는 서비스 포트만 연결 →
        경로 규칙과 무관하게 밖에서 안 닿음. exposure = health, prometheus만(env·heapdump 등 안 열림), 공통 태그 application={앱 이름}.
        **probe는 서비스 포트 /livez·/readyz**(probes.enabled + add-additional-paths, Spring 권장 — 관리 포트만 보면 서비스 포트가 막혀도 살아 있다고 봄).
        k8s probe 경로 변경 + containerPort management(Service에는 안 넣음), 환경변수 MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED 삭제(yml로),
        Dockerfile HEALTHCHECK = 관리 포트 /actuator/health(전체 상태, 의미 유지). mcp-server 관리 포트는 management.server.address = ${server.address}
        (관리 포트는 server.address를 물려받지 않음 → 로컬 127.0.0.1, 클러스터 0.0.0.0 — bootRun으로 두 포트 모두 127.0.0.1 확인).
        coupon-api 보안: /actuator/prometheus·/livez·/readyz permitAll (보안 설정은 두 포트 모두에 걸림, 관리 포트는 네트워크로 막음).
        테스트: 모듈마다 ManagementPortTest(RANDOM_PORT 실제 서버 — 관리 포트 지표·태그, 서비스 포트엔 actuator 없음, probe 200, env 안 열림).
        **테스트 메모**: @SpringBootTest는 지표 내보내기를 끈다 → @AutoConfigureObservability(tracing = false)로 켜야 /actuator/prometheus가 생김.
        없는 주소는 coupon-api에서 /error(로그인 필요)로 가 비로그인엔 401(404 아님). 고정 포트 테스트(McpToolsTest, WebChatScaleOutTest의 B)는 management.server.port=0.
        web-chat-service 커넥션 풀 지표는 **테스트 환경에서만** jdbc_connections_max/min뿐이고, 실제 bootRun에서는 hikaricp_* 정상(10-2에서 확인).
        coupon-batch는 짧게 끝나는 프로세스라 제외(필요하면 Pushgateway 또는 실행 이력 표).
        k8s·Docker 이미지 반영은 다시 빌드할 때(다음에 클러스터를 켤 때 coupon-api·llm-service·mcp-server·web-chat-service 이미지 재빌드 + apply)
  - [x] 10-2) compose에 Prometheus + Grafana (2026-12-06) — `docker compose --profile monitoring up -d`, Prometheus http://localhost:9090 / Grafana http://localhost:3000 (admin).
        파일: infra/monitoring/prometheus/prometheus.yml(대상 = host.docker.internal:9080~9083, 15초, 보관 7일), grafana/provisioning/(데이터 소스 uid prometheus·대시보드 폴더 등록),
        grafana/dashboards/coupon-rush-overview.json(앱 UP/DOWN·초당 요청·5xx 비율·p95·URL별 p95·힙·GC·DB 커넥션·Kafka lag, 패널마다 description에 설명). **대시보드는 JSON 파일이 기준**(화면 수정은 Export해서 옮김).
        이미지 prom/prometheus:v3.16.0(0C/2H), grafana/grafana:13.3.2(4C/31H — Go stdlib·Alpine openssl/zlib, ubuntu판도 3C/20H) → 두 포트 모두 **127.0.0.1에만** 열고 10-5에서 재검토.
        prometheus.yml이 대상마다 application 라벨을 붙인다(앱이 꺼지면 앱 태그가 없어 up만 남으므로). mcp-server는 관리 포트가 127.0.0.1이라 컨테이너에서 안 닿아 **평소 DOWN이 정상**
        (볼 때만 `--args="--management.server.address=0.0.0.0"`), llm-service 컨테이너(llm 프로필)도 포트를 안 열어 DOWN — bootRun일 때만 수집.
        새 env GRAFANA_ADMIN_PASSWORD: compose `${...:?}`는 **꺼진 프로필 서비스까지 검사해 평소 compose up을 멈춘다** → `:-` + Grafana entrypoint가 비어 있으면 종료(기본 admin/admin 방지).
        앱 4개 application.yml에 percentiles-histogram http.server.requests(p95용 버킷, coupon-api ManagementPortTest가 검사).
        PromQL 메모: 5xx 비율은 오류가 0번이면 분자가 없어 빈 그래프 → `(5xx or 전체 * 0) / 전체`. 라벨 값의 `.`은 `_`로 바뀐다(coupon-issue-requests_DLT).
        Kafka lag는 컨슈머가 파티션을 받은 뒤부터 나온다(기동 직후 잠깐 없음).
        "URL·상태 코드별 요청 수" 표 패널(increase[$__range], instant): **처음 나타난 라벨 조합의 첫 요청은 increase가 세지 않는다**(이전 값 없음 — 관리자 생성 1번이 0건).
        `http://localhost`(포트 80)는 **클러스터 게이트웨이**라 수집 대상이 아니다 — bootRun 앱을 보려면 프론트 http://localhost:5173. 클러스터 수집은 10-5.
        Grafana 취약점은 A(공식 이미지 그대로, 127.0.0.1에만)로 결정 2026-12-06 — Go 쪽(Critical 3)은 Grafana 새 빌드, Alpine 쪽(zlib 등)은 apk upgrade로 고칠 수 있음 실제 확인: 앱 3개 bootRun + 요청 → 모든 패널 쿼리에 값, Grafana API로 데이터 소스 OK·패널 9개·익명 401
  - [x] 10-3) 업무 지표 — 2026-12-06 결정: 묶음 셋으로 나눠 한 번에 하나(a 발급 → b LLM·검색 → c 채팅), 새 대시보드 "업무 지표"(coupon-rush-business.json)
    - [x] 10-3a) 발급 (coupon-api, 2026-12-06) — 실제 확인: bootRun + 5173에서 발급 1번·같은 이벤트 다시 1번 → success 1·duplicate 1·COMPLETED 1·반영 시간 1건(0.16초), Prometheus 저장값 일치. 확인 중 메모리 부족 → Kubernetes를 끄고 확인(클러스터 + compose + bootRun 동시는 이 PC에 무거움)
          coupon/issue/CouponIssueMetrics(요청 경로): coupon_issue_decisions_total{result=Lua 판정 5종 소문자}(동기·비동기 모두), coupon_issue_publish_failures_total.
          async/CouponIssueConsumerMetrics(처리 경로, AtomicLong → Micrometer, 읽는 메서드는 그대로): coupon_issue_results_total{status, reason}(DB 확정 후 1건씩 —
          중복 메시지는 안 셈), coupon_issue_completion_seconds(히스토그램, 지금 - Redis 판정 시각), coupon_issue_consumer_{failed_deliveries, dlt_published, duplicates_skipped}_total.
          **태그는 정해진 값만**(결과·사유) — 쿠폰·회원 ID 금지(값마다 시계열, 이벤트별은 9단계 통계). **카운터는 기동 때 모든 값으로 미리 만든다** → 0 이 보이고 increase() 첫 1건 누락이 없다.
          발급 경로 추가 비용 = 메모리 숫자 +1. 테스트: CouponIssueMetricsTest(5, 실제 Kafka·Redis·DB — 값은 테스트 전후 차이로, 같은 registry 공유),
          AsyncCouponIssueRequesterTest(SimpleMeterRegistry), ManagementPortTest(Prometheus 이름).
          테스트 메모: 같은 컨텍스트 registry 를 공유해 Timer.max 는 다른 테스트 값이 남는다(AsyncCouponIssueFlowTest 가 90분 전 시각 메시지 → 5,400초) — max 로 검증하지 말 것
    - [x] 10-3b) LLM·검색 (2026-12-06) — 화면 확인: 검색 5(새로 4·캐시 1)·문구 추천 3(새로 2·캐시 1)·챗봇 4(mcp-server 없이 → LLM_UNAVAILABLE, 도구 호출 0·토큰 0)이 DB·coupon-api·llm-service 지표 모두 일치, 예산 게이지 936 = 토큰 합. llm-service 중단 → TIMEOUT 은 테스트로만.
          llm-service processing/LlmMetrics: llm_requests_processed_total{type, outcome(completed·failed·cached·budget_rejected·replayed·skipped_*), reason}(요청당 1건,
          process() 바깥에서 한 번 — 예외로 끝나면 안 셈), llm_tokens_total{type, direction}, llm_call_seconds{type, status}(실제 호출만, 챗봇은 도구 루프 전체),
          게이지 llm_budget_used_tokens(**Redis 장부 llm:usage 를 긁을 때 읽음** — 예산 판정과 같은 숫자, 재시작·한국 날짜 경계 무관, 여러 대면 max) / llm_budget_daily_tokens.
          chatbot/ChatbotToolMetrics: llm_chatbot_tool_calls_total{tool, outcome(success·error·limit)} — **모델이 지어낸 도구 이름은 other**(태그 폭발 방지, 도구 추가 시 목록에도).
          coupon-api llm/LlmRequestMetrics: llm_requests_rejected_total{type, reason(rate_limited·daily_limit·budget_exceeded)}(admit() 가 예산·한도 검사를 감쌈),
          llm_requests_finished_total{type, status, reason} — **조건부 UPDATE 가 1행일 때만**(결과 반영·조회 때 TIMEOUT·스케줄러 TIMEOUT·발행 실패) → 재전달·폴링·경합에도 요청당 1건.
          결과 메시지에 type 이 없어 반영 직후 행을 한 번 더 읽는다. 스케줄러는 기능별 UPDATE(timeoutAllExpiredOfType, 옛 timeoutAllExpired 삭제)로 건수를 나눔.
          llm_results_late_total{type} = TIMEOUT·PUBLISH_FAILED 로 끝난 요청에 온 결과만(같은 결과 재전달은 안 셈 — 버려진 비용 신호).
          search/EventSearchMetrics: event_search_requests_total{path(ai·keyword), reason} — **접수(POST) 때 한 번**(조회 폴링마다 세면 부풀음). AI 결과는 finished{type=event_search}.
          대시보드 업무 지표에 LLM·검색 구역(패널 10개). 테스트: llm-service CostControlFlowTest(지표 4)·ChatbotOrchestratorTest(도구 2)·ManagementPortTest,
          coupon-api EventSearchApiTest 지표(4)·ManagementPortTest. 실제 확인: bootRun 2개 + 같은 검색 2번 → ai 2·completed 1·cached 1·finished completed 2·토큰·예산 게이지, Prometheus UP.
          메모: coupon-api 재시작 직후 llm-results 파티션 배정(약 15초) 전 결과는 배정 뒤 반영된다(유실 아님)
    - [x] 10-3c) 채팅 (web-chat-service, 2026-12-06) — 브라우저 확인: 회원 창 + 시크릿 창(비로그인) → 연결 member 1·anonymous 1(TCP 2와 일치), 창 닫으면 줄어듦,
          보냄 5 = 방에 전달 5 = 저장 5 = DB web_chat_messages 5행, 도배 거절 3. 빈 메시지·DB 장애 중 저장 실패는 테스트로만.
          room/WebChatMetrics: web_chat_connections{kind=member·anonymous}(게이지 — 세션 ID 맵을 긁을 때 셈. Spring 이 같은 세션 끊김을 두 번 낼 수 있어
          단순 ±1 이 아니라 맵 삭제로), web_chat_connection_rejections_total{reason}(입구 검사가 ERROR 프레임을 보낼 때 — unauthorized·forbidden_destination·
          login_required·error), web_chat_messages_sent_total(컨트롤러, 발행 성공 뒤), web_chat_send_rejections_total{reason}(컨트롤러 예외 처리기 —
          rate_limited·empty_message·message_too_long·invalid_message·unavailable), web_chat_messages_relayed_total / web_chat_relay_dropped_total(Redis 리스너 —
          서버 N 대면 relayed = sent × N). 저장: WebChatHistoryWriter 의 AtomicLong → Micrometer web_chat_history_{saved, failed_attempts}_total,
          web_chat_history_dropped_total{reason=queue_full·gave_up}, 게이지 web_chat_history_queue_size (savedCount() 등 읽는 메서드는 그대로).
          **방(이벤트)·회원 ID 는 태그 금지.** 대시보드 업무 지표에 채팅 구역(패널 6개, 기존 줄은 그대로 두고 끝에 추가).
          연결 수 패널은 **쌓기(stacking) 끔** — 쌓으면 위 선(member)이 합계 높이(member + anonymous)에 그려져 "member 2"로 읽혔다(브라우저 확인 중 발견).
          확인 메모: 같은 브라우저의 새 창·탭은 refresh 쿠키를 같이 써서 회원 연결 — 비로그인은 시크릿 창. 개발 모드(StrictMode)는 창마다 티켓 2번(연결 열었다 닫고 다시).
          테스트: WebChatRoomTest 지표 4개(연결 수 증감·보내기 거절 사유별·연결 거절·0 으로 미리 있음), ManagementPortTest(이름). web-chat-service 84개 통과
  - [x] 10-4) 알림 규칙 (2026-12-06) — 2026-12-06 결정: 보낼 곳 없이 화면에서만(Alertmanager), 로컬 앱 다운은 mcp-server만 제외. 자바 코드 변경 없음.
        규칙 infra/monitoring/prometheus/rules/coupon-rush.rules.yml(13개, 그룹 4): 서버 — AppDown(up == 0, 1분, critical), HighHttp5xxRate(5% 넘음 **그리고 초당 0.1건 이상** —
        적은 표본 오판 방지, 5분), SlowResponses(p95 > 1초, 10분), DbConnectionPending(2분), HeapAlmostFull(90%, 최대가 -1 인 영역 빼고, 10분) /
        발급 — IssuePublishFailed(critical)·IssueSentToDlt·IssueStockNotReady(increase[5m] > 0, for 없음 = 한 건이면 바로, 5분 뒤 저절로 해제), KafkaConsumerLagHigh(1,000, 5분) /
        LLM — 예산 80%, 10분에 TIMEOUT 3건 넘음 / 채팅 — 저장 포기, 대기열 1,000(2분). annotations 는 한국어 + 어디를 볼지.
        Alertmanager(prom/alertmanager:v0.35.1, 0C/1H, monitoring 프로필, 127.0.0.1:9093, 볼륨 alertmanager-data): 수신자 screen-only(보낼 곳 없음),
        group_by [alertname, application], 30s / 5m / 4h, 억제 = AppDown 이면 같은 앱의 warning 숨김. 메신저로 받으려면 receivers + 웹훅은 파일·환경변수(비밀값).
        prometheus.yml rule_files(/etc/prometheus/rules/*.rules.yml — 테스트 파일 *.rules.test.yml 은 안 읽힘) + alerting(alertmanager:9093, compose 네트워크).
        테스트: rules/coupon-rush.rules.test.yml — promtool(이미지 안) 7개 시나리오(앱 다운 pending → firing → 해제·mcp-server 제외, 5xx 높음 / 요청 적으면 안 뜸, p95 1.95s,
        발행 실패 즉시·5분 뒤 해제, 예산 90%, 채팅 대기열), annotations 문구까지 비교. 실행 명령은 README 2-5. 문법 검사 promtool check rules, amtool check-config.
        실제 확인: 꺼 둔 llm-service → AppDown firing → Alertmanager 도착(한국어 요약), web-chat-service 를 끄면 80초 뒤 도착(수집 최대 15초 + for 1분 + 계산),
        다시 켜면 37초 뒤 양쪽에서 해제. 메모: 로컬은 bootRun 안 한 앱이 늘 AppDown 으로 뜬다(정상). 클러스터(10-5)에서는 mcp-server 제외를 풀 것
        업무 알림 재현: llm-service 를 끈 채 자연어 검색 4번(POST /api/coupons/search, 공개) → 15초 뒤 TIMEOUT 4 → 58초 뒤 LlmTimeoutsFrequent firing.
        건수 요약은 {{ printf `%.0f` $value }} — increase() 가 구간 끝을 추정해 "4.035건"처럼 나와서. 템플릿 안 따옴표는 백틱(YAML 큰따옴표와 충돌)
  - [ ] 10-5) 클러스터에 모니터링 올리기 ← **다음 작업** (2026-12-06 설명까지 함, 시작 안 함). compose 의 Prometheus·Grafana·Alertmanager 를 Kubernetes 안으로.
        **아직 안 정한 것 (다음 세션에서 사용자에게 먼저 물을 것)** — 제안:
        ① 설치 방식: A. 직접 YAML + Kustomize(추천 — Pod 자동 찾기·RBAC 를 직접 봄, 합계 약 0.5GB) / B. kube-prometheus-stack Helm(실무 흔함, Operator·기본 알림 수십 개, 1~1.5GB — 이 PC 엔 빠듯)
        ② kube-state-metrics 추가(추천 — Pod 재시작 반복·Deployment 가용 Pod 부족 알림, 약 50MB)
        ③ 범위: 10-5a 로컬 Kubernetes 먼저 → 10-5b AWS 는 따로(ECR push·eksctl 은 요금 — 실행 전 확인)
        계획(A 기준): 네임스페이스 monitoring + Prometheus(PVC, Pod 목록 읽는 RBAC, kubernetes_sd pod — 컨테이너 포트 이름 management 인 Pod 만) + Grafana + Alertmanager,
        설정 파일은 infra/monitoring/ 원본을 local-setup.ps1 이 ConfigMap 으로(Kustomize 는 폴더 밖 파일을 못 읽음, postgres-init 과 같은 방식), Grafana 비밀번호 Secret,
        밖(게이트웨이)에 안 열고 kubectl port-forward 로만. NetworkPolicy 에 Prometheus → 관리 포트 허용(EKS 는 정책을 지켜서 mcp-server 9082 가 막힘).
        AppDown 의 mcp-server 제외를 규칙에서 빼고 compose 수집 설정 쪽 표시(예: 라벨)로 옮김(클러스터에선 mcp-server 관리 포트에 닿음).
        **앱 이미지 4개 재빌드 + rollout 필요** — 클러스터 이미지엔 10-1(관리 포트·/livez probe)·10-3(업무 지표)이 아직 없다.
        확인: Targets 에 Pod 6개(coupon-api 2·web-chat 2·llm 1·mcp 1) UP, 대시보드가 2대 합으로, Pod 삭제 → 알림.
        ⚠ 이 PC(15.5GB)는 클러스터를 켜는 동안 **compose 스택을 내린다**(클러스터 + compose + bootRun 동시는 메모리 부족 — 2026-12-06 bootRun 이 두 번 강제 종료됨).
  - 2026-12-06 결정: compose 먼저(10-1~10-4 완료) → 클러스터는 10-5
