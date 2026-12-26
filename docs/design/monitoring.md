# 모니터링 (10단계) — Prometheus + Grafana + Alertmanager

관리 포트 지표, compose 모니터링, 업무 지표, 알림 규칙, 다음 작업 10-5 계획. 실행 방법은 README 2-5.

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## 진행 기록 (10-1 ~ 10-5)
- [x] 10. 모니터링 — Prometheus + Grafana (2026-12-04 추가, **2026-12-10 완료**) — 10-1~10-4 compose, 10-5a 로컬 Kubernetes, 10-5b AWS EKS. 제안 순서(한 번에 하나):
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
          event_search_semantic_total{result=used|unavailable|skipped}(7단계 E3) — 결과를 만들 때마다 뜻 검색(벡터)을 썼나. unavailable = embedding-service 문제로 키워드 결과만.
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
  - [x] 10-5) 클러스터에 모니터링 올리기 (10-5a 2026-12-09, 10-5b 2026-12-10 완료). compose 의 Prometheus·Grafana·Alertmanager 를 Kubernetes 안으로.
        **2026-12-08 결정**: ① 설치 = **kube-prometheus-stack Helm**(실무에서 가장 흔한 방식 — 처음 제안은 직접 YAML 이었으나 사용자가 Helm 선택)
        ② kube-state-metrics 추가(차트에 포함) ③ 10-5a 로컬 Kubernetes 먼저 → 10-5b AWS 는 따로(ECR push·eksctl 은 요금 — 실행 전 확인).
        Helm 은 모니터링에만 쓴다 — 우리 앱·데이터 저장소는 그대로 Kustomize(base + overlays).
    - [x] 10-5a) 로컬 Kubernetes (2026-12-08 파일 작성, 2026-12-09 수동 확인 완료)
          파일: infra/k8s/monitoring/values-local.yaml(차트 94.5.0 설정), infra/k8s/monitoring/pod-monitor.yaml(+ kustomization.yaml), infra/k8s/monitoring-setup.ps1(설치).
          구성(네임스페이스 monitoring, 릴리스 이름 monitoring): Prometheus Operator + Prometheus(PVC 5Gi, 보관 7일, 15초) + Alertmanager + Grafana + kube-state-metrics.
          **끈 것**: node-exporter(노드가 이 PC 하나, WSL 에서 호스트 경로 붙이기가 자주 실패), etcd·controller-manager·scheduler·kube-proxy 수집과 그 규칙
          (kubeadm 은 127.0.0.1 에만 열려 못 긁음 → 켜 두면 "…Down" 알림이 늘 울림, EKS 도 관리형이라 못 긁음), 기본 알림 중 Watchdog·InfoInhibitor(보낼 곳 없음).
          메모리 요청 합계 약 0.6GB(limits 합 약 1.9GB — 2026-12-09 Grafana 384Mi → 512Mi).
          **원본은 infra/monitoring/ 하나**(compose 와 같은 파일) — monitoring-setup.ps1 이 만든다: Secret grafana-admin(.env GRAFANA_ADMIN_PASSWORD),
          Secret alertmanager-coupon-rush(alertmanager.yml → 키 alertmanager.yaml, values 의 configSecret), ConfigMap coupon-rush-dashboards(라벨 grafana_dashboard=1,
          annotation grafana_folder=Coupon Rush → Grafana sidecar 가 읽음), PrometheusRule coupon-rush(rules.yml 을 spec 아래로 들여쓴 것). 그다음 kubectl apply -k infra/k8s/monitoring.
          **우리 앱 수집 = PodMonitor**(Service 가 아니라 Pod — 관리 포트는 Service 에 없음): 네임스페이스 coupon-rush, app.kubernetes.io/name 이 앱 4개, 포트 이름 management.
          relabel 로 job=spring-apps, application=Pod 라벨 → compose 와 같은 이름이라 대시보드·알림 규칙을 고치지 않고 그대로 쓴다.
          values 의 *SelectorNilUsesHelmValues: false — 기본은 Helm 릴리스 라벨이 붙은 PodMonitor·규칙만 읽는다(우리 것은 kubectl 로 넣어서 라벨이 없음).
          AppDown 의 mcp-server 제외를 규칙에서 빼고 compose prometheus.yml 대상 라벨 down_expected="true" 로 옮김(규칙: down_expected!="true") — 클러스터에선 mcp-server 도 감시.
          NetworkPolicy mcp-server-ingress 에 monitoring 네임스페이스의 Prometheus → 9082 허용 추가(Docker Desktop 은 정책을 안 지켜 로컬에선 차이 없음, EKS 에서 필요).
          화면은 게이트웨이에 붙이지 않고 kubectl port-forward 로만(Grafana 3000, Prometheus 9090, Alertmanager 9093).
          PowerShell 메모: 한글이 든 파일을 `kubectl create … --dry-run -o yaml | kubectl apply` 로 넘기면 5.1 파이프가 한글을 깨뜨린다 → 지우고 다시 만들기 / UTF-8 임시 파일.
          **앱 이미지 4개 재빌드 + rollout 필요** — 클러스터 이미지엔 10-1(관리 포트·/livez probe)·10-3(업무 지표)이 아직 없다.
          **빈틈 메우기 — 알림 AppNoAvailablePods(클러스터 전용, 규칙 14개째)**: 클러스터에서는 Pod 가 없어지면 수집 대상 자체가 사라져 up 이 0 이 아니라 "없음" → AppDown 이 못 잡는다.
          kube-state-metrics 의 kube_deployment_status_replicas_available == 0 (spec > 0 인 것만 — 일부러 0 대로 줄인 것은 제외) 1분 → critical. deployment → application 으로 label_replace 해서
          Alertmanager 억제·묶음이 AppDown 과 같게. compose 에는 이 지표가 없어 아무것도 안 함. promtool 테스트 추가(가용 0 → 3분 firing, spec 0 인 mcp-server 는 제외).
          실제 확인(2026-12-08): 앱 이미지 4개 재빌드 + rollout → monitoring-setup.ps1(helm --wait 약 7분, 이미지 첫 내려받기 포함) → Pod 5개 Running(operator·prometheus·alertmanager·grafana 3/3·ksm).
          Targets: spring-apps **6개 UP**(coupon-api 2·web-chat 2·llm 1·mcp 1 — mcp-server 도 클러스터에선 수집됨), 차트 기본 대상(apiserver·kubelet·coredns·ksm 등)도 UP.
          규칙: 우리 4묶음 14개 health ok, 알림 없음(설치 직후 KubeAPIDown 이 잠깐 pending → 해제). sum by (application)(rate(http_server_requests…)) 가 앱별로 2대 합.
          Grafana: 데이터 소스 uid prometheus OK, "Coupon Rush" 폴더에 대시보드 2개 + 차트 기본 20개, 익명 401. ksm 가용 Pod: coupon-api 2·web-chat 2·llm 1·mcp 1·gateway 1.
          **수동 확인 (2026-12-09 완료 — manual-check.md 기록표)**:
          ① 브라우저로 Grafana(port-forward 3000) 대시보드 2개 눈으로 보기 — 패널마다 값, 2대 합, 차트 기본 대시보드(Pod CPU·메모리)
          ② AppNoAvailablePods 실제로 울리기 — 지금은 promtool 로만 확인(롤링 업데이트가 옛 Pod 를 남겨 0 대가 잘 안 됨).
             방법 예: kubectl patch 로 strategy Recreate + 없는 이미지 태그 → 1분 뒤 Alertmanager(9093) 도착 확인 → 되돌리기(rollout undo)
             **✅ 2026-12-09 확인 (llm-service)**: 14:13:48 Recreate + 이미지 :nope → 새 Pod ImagePullBackOff(가용 0) → 14:14:14 pending → 14:15:15 firing
             → 14:15:21 Alertmanager 도착(application=llm-service, severity=critical, receiver screen-only, summary "llm-service 에 준비된 Pod 가 하나도 없음")
             → apply -k 로 이미지 복구 → 14:16:29 Prometheus·Alertmanager 모두 해제. 시작부터 도착까지 약 1분 30초.
             ⚠ 되돌리기 함정: 매니페스트에 strategy 가 없어서 `apply -k` 도 `rollout undo` 도 **Recreate 를 되돌리지 않는다**(이미지만 돌아옴)
             → strategy 를 RollingUpdate(maxSurge·maxUnavailable 25%)로 다시 patch 해야 한다 (template 이 안 바뀌어 Pod 재시작 없음).
             메모: 알림 라벨에 pod·instance 가 kube-state-metrics 의 것으로 붙는다(앱 Pod 아님) — 볼 때 헷갈리지 않게. 같은 시각 차트 기본 KubeAPIErrorBudgetBurn 이
             firing 중이었음(Docker Desktop 재시작 때 API 오류로 보임, 이 테스트와 무관)
          ③ 다른 PC 라면 먼저: 앱 이미지 4개 재빌드 + rollout(10-1·10-3 반영), Helm 설치, infra/.env GRAFANA_ADMIN_PASSWORD, compose 끄기
          ⚠ 이 PC(15.5GB)는 클러스터를 켜는 동안 **compose 스택을 내린다**(클러스터 + compose + bootRun 동시는 메모리 부족 — 2026-12-06 bootRun 이 두 번 강제 종료됨).
          **로컬 한계 (2026-12-09 확인)**: 차트 기본 대시보드 "Kubernetes / Compute Resources / *"(Pod CPU·메모리)는 Docker Desktop 에서 **No data**.
          Docker Desktop(런타임 docker 29, kubelet 1.36) 의 kubelet cAdvisor 가 **Pod 단위 cgroup 지표만** 내고 container·image 라벨이 비어 있다
          (id=/kubepods/…/pod<UID>) → 차트 기록 규칙 node_namespace_pod_container:* 이 container!="" 조건이라 0건. Pod 단위 원본 지표는 들어온다 —
          Explore 에서 `sum by (pod)(container_memory_working_set_bytes{namespace="coupon-rush"})`, `sum by (pod)(rate(container_cpu_usage_seconds_total{namespace="coupon-rush"}[5m]))`.
          결정: 로컬용 Pod 단위 대시보드는 만들지 않고 기록만, 기본 대시보드는 10-5b(EKS, containerd)에서 확인.
          **Grafana 재시작 (2026-12-09)**: 메모리 약 330Mi / 제한 384Mi 에서 응답이 느려져 liveness 실패로 재시작 → 그때 열어 둔 port-forward 는 끊긴 채 남아 브라우저가 계속 기다린다(다시 실행).
          Prometheus 조회를 스크립트로 할 땐 port-forward 대신 `kubectl get --raw "/api/v1/namespaces/monitoring/services/monitoring-kube-prometheus-prometheus:9090/proxy/api/v1/query?query=…"` 가 안정적.
    - [x] 10-5b) AWS (2026-12-10 완료) — 10-5a 뒤. EKS 는 NetworkPolicy 를 지키므로 9082 허용 규칙 확인.
          차트 기본 대시보드(Pod CPU·메모리)가 나오는지 확인 — 로컬 Docker Desktop 에선 cAdvisor 한계로 안 나옴(10-5a 로컬 한계)
          **2026-12-10 파일 작성 (배포 전)** — 2026-12-10 결정: node-exporter 켬.
          - infra/k8s/monitoring/values-aws.yaml: values-local.yaml **위에 덧붙이는 것**(helm -f 두 개, 뒤가 이김) — 같은 설정을 두 파일에 따로 두면 어긋나서 다른 것만 적는다.
            ① nodeExporter 켬 + 리소스(요청 10m/32Mi, 제한 96Mi) + defaultRules node·nodeExporterAlerting·nodeExporterRecording 켬 — EKS 는 진짜 EC2 노드 2대라
            "8GB 노드에 얼마나 남았나"를 본다(로컬은 WSL 호스트 경로 문제로 끔). ② Prometheus PVC storageClassName gp3 명시(기본 StorageClass 라 없어도 되지만
            기본값이 바뀌면 조용히 달라지지 않게). 컨트롤 플레인·kube-proxy 수집은 EKS 도 끔(그대로).
          - monitoring-setup.ps1 `-Target local|aws`(기본 local): aws 는 aws-common.ps1 을 dot-source → Assert-EksContext + StorageClass gp3 확인.
            ⚠ dot-source 를 스크립트 변수보다 **먼저** — PowerShell 변수는 대소문자를 안 가려 aws-common 의 $Namespace(coupon-rush)가 $namespace(monitoring)를 덮는다.
          - aws-teardown.ps1: monitoring 네임스페이스가 있으면 helm uninstall → StatefulSet → PVC 삭제(Prometheus PVC 는 volumeClaimTemplate 이라 남음),
            남은 EBS 조회에 monitoring 태그. aws-common 에 $MonitoringNamespace.
          - 확인(배포 없이): helm template 로컬/AWS 비교 — AWS 만 node-exporter DaemonSet·storageClassName gp3·node 규칙, Watchdog·스케줄러 규칙은 둘 다 없음.
            스크립트 3개 구문 검사 통과(BOM 유지). **실제 동작은 클러스터를 만든 뒤** (manual-check 기록표 "AWS 모니터링 (10-5b)").
          - 실행 때 주의: ECR 이미지는 2026-12-03 것(10-1·10-3 전)이라 aws-setup 을 `-SkipBuild` 없이.
          **실제 확인 2026-12-10 (EKS, manual-check 기록표 "AWS 모니터링 (10-5b)" 9개 모두 ✓ — 동작 확인만, 숫자는 기록 안 함)**:
          eksctl create → aws-setup(이미지 다시 빌드) → monitoring-setup -Target aws → Pod·PVC(gp3) 정상, Target health 의 coupon-rush-apps 6개 UP(**mcp-server 9082 —
          NetworkPolicy 허용 규칙이 EKS 에서 실제로 통함**), node-exporter 2·kubelet·cAdvisor UP, **차트 기본 Pod CPU·메모리 대시보드 값 나옴**(로컬 No data 는 Docker Desktop 한계로 확정),
          Node Exporter / Nodes, 우리 대시보드 2개 값. 알림: llm-service :nope → 06:00:43 UTC AppNoAvailablePods firing → Alertmanager 도착(AppDown 도 함께 — Pod 가 없으면 수집 대상도 없어짐) → 되돌린 뒤 해제.
          차트 기본 KubeCPUOvercommit 는 늘 firing(노드 2대라 한 대가 죽으면 CPU 요청을 못 담음 — 학습용 크기라 그대로 둠).
          aws-teardown 후 aws CLI 조회: EKS·스택·EC2·EBS(monitoring 디스크 포함)·로드밸런서·EIP·NAT·VPC·ENI 0, 남은 것 ECR 만.
          메모: 알림은 Grafana 의 Alerting 메뉴(Grafana 자체 알림)가 아니라 Alertmanager 화면 localhost:9093 에서 본다.
  - 2026-12-06 결정: compose 먼저(10-1~10-4 완료) → 클러스터는 10-5

## 임베딩 서비스 모니터링 (7단계 E5 ④, 2026-12-23)

embedding-service(Python)는 10단계 뒤에 생겨서 따로 붙였다. 앱 쪽 지표는 E1 에서 이미 있었다(관리 포트 9085 `/actuator/prometheus` — Spring 과 같은 경로로 맞춤).

- **2026-12-23 결정**: ① job 을 **embedding-service 로 따로**(spring-apps 에 넣으면 힙·GC·http_server_requests 패널과 5xx·힙 규칙에 빈 줄만 생김). 공통은 "꺼짐" 하나 →
  AppDown 이 `job=~"spring-apps|embedding-service"`. AppNoAvailablePods 는 원래 네임스페이스의 모든 Deployment 라 그대로 잡는다.
  ② compose 대상은 `down_expected: "true"`(mcp-server 와 같은 표시) — 선택 프로필이라 평소 꺼져 있어 알림이 늘 울리게 된다. 클러스터 PodMonitor 에는 안 붙임(늘 감시).
- 수집: compose prometheus.yml job embedding-service → `embedding-service:9085`(같은 compose 네트워크, 호스트에는 9085 를 안 엶 — 호스트 `uv run` 이면 DOWN).
  클러스터 infra/k8s/monitoring/pod-monitor.yaml 에 PodMonitor coupon-rush-embedding(라벨 app.kubernetes.io/name=embedding-service, 포트 management, job·application relabel).
  NetworkPolicy embedding-service-ingress 는 E5 ③ 에서 이미 monitoring 의 Prometheus → 9085 를 허용해 둠.
- 알림(그룹 coupon-rush-embedding, 모두 warning — 꺼져도 검색은 키워드 결과로 동작): 규칙 14 → 18개 (2026-12-26 에 EmbeddingErrors 추가 → 19개)
  - EmbeddingUnavailable: coupon-api 가 본 실패 = `event_search_semantic_total{result="unavailable"}` + `coupon_embedding_attempts_total{result="failure"}` 의 10분 increase > 2.
    쓰는 쪽이 실제로 겪는 문제를 본다 — compose 에서 AppDown 을 뺐어도 기능을 켠 채 서비스가 없으면 이것이 뜬다.
  - EmbeddingUnauthorized: `embedding_requests_total{outcome="unauthorized"}` 5분에 1건이라도 — 거의 항상 두 서비스의 EMBEDDING_API_TOKEN 불일치.
  - EmbeddingErrors(2026-12-26 추가): `embedding_requests_total{outcome="error"}` 5분에 1건이라도 — 모델 계산 중 예외. invalid(부르는 쪽 버그)·not_ready(기동 직후)는 안 본다.
  - EmbeddingSlowQueries: 검색어(kind=query) p95 > 0.5초 10분 — coupon-api 가 1초까지만 기다리므로 그 절반. passage(묶음, 32개면 0.6초)는 안 본다.
  - EmbeddingMemoryHigh: `process_resident_memory_bytes{job="embedding-service"}` > 1.25GiB 5분 — 제한 1536Mi 의 약 80%. 값은 Linux 에서만(호스트 uv run 은 Windows).
  - 규칙 라벨 **application: embedding-service**(2026-12-26 추가) — sum() 이 라벨을 지워서 직접 붙인다. 있어야 Alertmanager 억제(AppDown 이면 같은 앱 warning 숨김)가
    임베딩 알림에도 걸린다. compose 는 down_expected 라 AppDown 이 안 뜨므로 실제 효과는 클러스터에서.
  - promtool 테스트 6개 시나리오 추가(AppDown embedding·down_expected 제외, Unavailable 2건 넘김/4건 firing/10분 뒤 해제, Unauthorized 즉시, Slow 975ms·passage 무시, Memory 1.304GiB).
- 대시보드: 업무 지표 끝에 "의미 검색 — 임베딩" 구역(행 id 104, 패널 24~30) — 상태(UP/DOWN), 뜻 검색 결과 표, 임베딩 요청(분당, 결과별), 계산 시간 p95(query·passage),
  쿠폰 벡터 만들기(create·backfill 성공·실패·저장, 분당), 메모리 vs 제한(vector(1610612736) 선), 벡터로 바꾼 글 표. 기존 패널은 글자 그대로 두고 끝에만 추가.
- 실제 확인 (compose, 2026-12-23): infra + embedding + monitoring 프로필 + coupon-api bootRun(llm-service 끔 → 검색은 TIMEOUT 뒤 FALLBACK 경로).
  Targets embedding-service UP, 규칙 4개 health ok. 검색 3건 → semantic used 3·embedding success 3·query 글 3, 틀린 토큰 curl 1건 → EmbeddingUnauthorized firing → Alertmanager 도착.
  embedding-service stop → 검색 3건 모두 UNAVAILABLE → 약 1분 뒤 EmbeddingUnavailable firing(요약 "4건" — increase() 의 구간 끝 추정, 10-4 메모와 같은 현상) → Alertmanager 도착,
  AppDown 에는 embedding-service 가 안 나옴(down_expected). 다시 켠 뒤 Grafana API 로 대시보드를 읽어 새 패널 쿼리 8개를 Prometheus 에 돌림 → 모두 값 있음(메모리 약 750MB).
  클러스터는 꺼져 있어 `kubectl kustomize infra/k8s/monitoring`(PodMonitor 2개)·promtool check config 까지만 — 클러스터 수집은 다음에 켤 때 monitoring-setup.ps1 다시 실행 후 Targets 확인.
