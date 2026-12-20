# 로컬 Kubernetes (8단계)

매니페스트·앱·게이트웨이·ShedLock·여러 대. 실행 명령은 README "로컬 Kubernetes로 실행", AWS는 [../aws-deploy.md](../aws-deploy.md).

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

- **로컬 Kubernetes 매니페스트 (8-2)**: infra/k8s/base(kustomization + postgres/redis/kafka.yaml) + overlays/local(지금은 base 그대로), 네임스페이스 coupon-rush.
  순서: `powershell -ExecutionPolicy Bypass -File infra/k8s/local-setup.ps1` → `kubectl apply -k infra/k8s/overlays/local`. 내리기 `kubectl delete -k infra/k8s/overlays/local`(PVC·데이터는 남음).
  - local-setup.ps1(BOM 있는 UTF-8): 네임스페이스 + Secret `postgres`(.env에서 POSTGRES_*·WEB_CHAT_DB_* 5개만 — 서비스마다 필요한 키만 Secret을 나눈다, 값은 임시 파일로 넘김)
    + ConfigMap `postgres-init`(infra/postgres/ 원본 — Kustomize는 자기 폴더 밖 파일을 못 읽어서 복사본 대신 스크립트). 여러 번 실행해도 됨(dry-run | apply).
    PowerShell 5.1 함정 두 개: Stop 설정에서 kubectl의 stderr가 오류가 됨(→ --ignore-not-found), `--from-file=(식)`은 인자 두 개로 쪼개짐(→ 변수).
  - **Namespace를 kustomization에 넣지 않는다** — `delete -k`가 네임스페이스를 지우면 PVC도 지워지고, hostpath는 PVC가 지워지면 데이터도 지운다(Delete).
    StatefulSet persistentVolumeClaimRetentionPolicy Retain. 데이터까지 지우려면 `kubectl delete pvc -n coupon-rush --all`.
  - **모든 Pod에 enableServiceLinks: false** — 켜 두면 Service마다 `{이름}_PORT=tcp://IP:포트` 등이 주입된다. Service `kafka` → KAFKA_PORT 등을 apache/kafka 이미지가 서버 설정으로 바꿔 깨지고,
    `redis`·`postgres` → REDIS_PORT·POSTGRES_PORT가 앱 설정 이름과 겹친다(8-3 앱 Pod도 반드시).
  - Service는 모두 headless(clusterIP None, Pod 하나). 주소: postgres:5432, redis:6379, Kafka는 **kafka-0.kafka.coupon-rush.svc.cluster.local:9092 하나**
    (compose의 리스너 두 개 → 하나. advertised가 클러스터 DNS라 PC에서는 접속 안 됨 → `kubectl exec kafka-0 -n coupon-rush -- /opt/kafka/bin/...`).
  - Postgres: PGDATA는 볼륨 하위 폴더, 초기화 ConfigMap은 defaultMode 0555(실행 권한 없으면 엔트리포인트가 source해서 스크립트의 set -eu가 번짐). 빈 PVC 첫 기동 때만 실행.
  - Redis: compose와 달리 **AOF 켬**(appendonly yes, everysec) — Pod 재시작 때 마지막 RDB 스냅숏 뒤 재고 차감이 사라지면 Redis ↔ DB 불일치.
  - Kafka: KAFKA_LOG_DIRS 볼륨, 힙 256m~512m(상한 1Gi), fsGroup 1000, probe는 tcpSocket(api-versions 스크립트는 JVM을 띄워 무거움).
  - 요청/상한: postgres 256Mi/768Mi, redis 64Mi/256Mi, kafka 768Mi/1Gi. compose 스택과 동시에 켜도 포트는 안 겹침(클러스터 Service는 밖에 안 열림), 메모리만 더 씀.
- **로컬 Kubernetes 앱 (8-3)**: base/{coupon-api, llm-service, mcp-server, web-chat-service}.yaml — Deployment(1대, 2대는 8-5) + Service(이름:포트 = coupon-api:8080,
  mcp-server:8082, web-chat-service:8083. llm-service는 받는 요청이 없어 Service 없음).
  - **application.yml은 그대로, 클러스터 값은 환경변수로 덮어쓴다**(relaxed binding): base/kustomization.yaml의 configMapGenerator `{앱}-config` —
    DB·Redis·Kafka 주소, mcp-server SERVER_ADDRESS=0.0.0.0·APP_MCP_ALLOWEDHOSTS(mcp-server:8082 추가)·APP_MCP_COUPONAPI_BASEURL·APP_MCP_FRONTENDBASEURL,
    APP_WEBCHAT_ALLOWEDORIGINS, FRONTEND_OAUTH2_REDIRECT_URI, LLM_PROVIDER=fake. 브라우저 주소는 8-4 게이트웨이 http://localhost 기준.
    generator라 이름에 해시가 붙어 **값을 바꿔 apply하면 Pod가 자동으로 다시 뜬다**. 클러스터 설정의 기준은 이 YAML(.env의 COUPON_ISSUE_MODE 같은 선택 값은 안 넘어감).
  - 비밀값은 local-setup.ps1이 앱마다 Secret `{앱}`(앱 이름과 같음)로 — coupon-api: DB·JWT·OAuth 6개·INTERNAL_API_TOKEN / llm-service: MCP_SERVICE_TOKEN·LLM_API_KEY /
    mcp-server: MCP_SERVICE_TOKEN·INTERNAL_API_TOKEN / web-chat-service: WEB_CHAT_DB_*. 선택 키가 비면 경고만.
  - probe: Spring health 그룹 liveness·readiness를 **서비스 포트의 /livez·/readyz**로(10-1부터 — 전엔 /actuator/health/liveness·readiness + 환경변수
    MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED, 지금은 application.yml probes.enabled + add-additional-paths), startup probe 2초×60(기동 대기 중 liveness가 죽이지 않게).
    JVM 힙 = JAVA_TOOL_OPTIONS -XX:MaxRAMPercentage=75. 요청/상한: coupon-api 512Mi/1Gi, llm·web-chat 384Mi/768Mi, mcp 256Mi/512Mi. 노드 요청 합계 메모리 약 2.9GB(10GB 중 29%).
  - 보안: runAsNonRoot(10001), readOnlyRootFilesystem + /tmp emptyDir, capabilities drop ALL, allowPrivilegeEscalation false, seccomp RuntimeDefault. enableServiceLinks false.
  - **이미지를 같은 :local 태그로 다시 빌드하면 Pod는 자동으로 안 바뀐다** → `kubectl rollout restart deploy/{앱} -n coupon-rush`.
  - **NetworkPolicy mcp-server-ingress(llm-service만 8082)는 Docker Desktop에서 동작하지 않는다** — kubeadm 방식에 정책을 지키는 CNI가 없음(kube-system에 kube-proxy뿐,
    다른 Pod에서 mcp-server 200 확인). 규칙은 남겨 둔다: k3s는 기본 지킴(kube-router), EKS는 VPC CNI network policy를 켜면 지킴 → AWS 때 다시 확인. 로컬에서 실제 차단이 필요하면 Calico 설치.
  - 클러스터 DB는 compose DB와 별개(빈 DB에서 Flyway V1~). 로그인은 8-4 입구 전까지 불가 → 확인은 시험 회원 + Secret의 JWT_SECRET으로 직접 서명한 access token
    (jjwt는 키 길이로 HS256/384/512, claims sub·token_type=access·jti·role·exp). 사람 MCP 클라이언트는 `kubectl port-forward -n coupon-rush svc/mcp-server 8082:8082`.
  - PowerShell 5.1로 kubectl exec -i 에 한글을 파이프하면 `$OutputEncoding`(기본 ASCII) 때문에 ?로 깨진다 → `$OutputEncoding = New-Object Text.UTF8Encoding($false)`.
- **임베딩 서비스 (7단계 E5 ③, 2026-12-20)**: base/embedding-service.yaml — Deployment 1대 + Service embedding-service:8085 + NetworkPolicy(coupon-api → 8085, Prometheus → 9085). mcp-server 와 같은 틀.
  - 1대·PDB 없음: 꺼져도 검색은 키워드 결과로 동작하고 벡터는 다시 뜬 뒤 채워진다. 관리 포트 9085 는 다른 앱처럼 Service 에 넣지 않는다(컨테이너 포트 이름 management 만).
  - 토큰: local-setup.ps1 이 EMBEDDING_API_TOKEN 을 Secret `embedding-service`·`coupon-api` 두 곳에. 주소는 coupon-api-config 의 EMBEDDING_SERVICE_URL.
  - probe: startup = /readyz(모델 읽기 약 3초, 최대 120초), liveness 는 timeout 3초(계산 중 CPU 를 다 써 늦어도 재시작하지 않게). 읽기 전용 루트·uid 10001 로 문제없이 뜬다(/tmp 만 쓰기).
  - 메모리 요청 1Gi / 상한 1536Mi. 측정: 기동 직후 714MiB, 긴 글 32개 묶음을 이어서 보내면 실제 사용(anon) 약 920MiB + 파일 캐시 약 430MiB = 합계 1360MiB.
    32개 묶음 3개를 동시에 보내면 anon 1281MiB 까지 늘고 합계가 상한에 닿지만 캐시가 비워져 OOM 은 없었다. 평소 부하는 묶음 1개(채우기, ShedLock) + 검색어 1개씩이라 여유가 있다.
    → 메모리 알림(E5 ④)은 캐시가 섞인 합계가 아니라 실제 사용 기준으로 볼 것. 동시에 큰 묶음을 보내는 기능이 생기면 상한부터 다시 잰다.
  - base 는 AWS 도 같이 쓰므로 overlays/aws 이미지 주소와 aws-setup.ps1 빌드·push 목록에도 넣었다(빠지면 EKS 에서 이미지를 못 받는다). EKS 에서는 아직 실행하지 않음.
- **게이트웨이 (8-4)**: base/gateway.yaml — Deployment gateway(이미지 coupon-rush/frontend:local = 프론트 정적 파일 + Nginx) + Service **LoadBalancer 80 → 8080**
  (Docker Desktop은 LoadBalancer를 PC의 localhost에 연다 → 브라우저 http://localhost). 클러스터의 유일한 입구.
  - 설정 frontend/nginx/: default.conf(라우팅·캐시) + snippets 두 개 — proxy-headers.conf(Host·X-Forwarded-*), security-headers.conf(nosniff·X-Frame-Options DENY·Referrer-Policy).
    snippet으로 나눈 이유: nginx는 location 안에 proxy_set_header / add_header가 하나라도 있으면 바깥 것을 **물려받지 않는다**(WebSocket·assets location에서 통째로 빠짐).
  - 라우팅은 Vite 프록시와 같다(규칙을 바꾸면 vite.config.ts와 함께): /api/web-chat/rooms/·= /ws/web-chat → web-chat-service:8083, /api/·/oauth2/·/login/oauth2/ → coupon-api:8080,
    그 밖은 정적 파일/SPA. **/internal/**, /actuator/**, mcp-server는 프록시 규칙에 없어서 백엔드에 닿지 않는다**(index.html이 나감).
  - **백엔드 연결 재사용 (2026-11-28, 8-6 M4에서 발견)**: upstream coupon_api(keepalive 32) / web_chat_service(16), keepalive_timeout 15s, keepalive_time 1m,
    Connection 헤더는 proxy-headers.conf에서 map 값(일반 요청 = 비움, WebSocket = upgrade) — 한 곳에서만 정한다(두 번 쓰면 헤더 두 개).
    이유: nginx 기본은 Connection: close라 요청마다 새 연결 → 닫힌 연결이 TIME_WAIT 60초 동안 임시 포트를 쥠 → 초당 약 470건 넘게 백엔드로 가면 포트(약 2.8만)가 바닥나 502.
    keepalive 32는 상한이 아니라 "쉬는 연결을 남겨 두는 수"(동시 요청이 넘치면 더 열고 끝나면 닫음). 필요한 동시 연결 ≈ 초당 요청 × 처리 시간(1,000건 × 5ms ≈ 5개).
    timeout 15s는 **Tomcat 유휴 제한(기본 60초)보다 짧게**(백엔드가 먼저 닫은 연결에 요청을 실으면 502), keepalive_time 1m은 Service가 연결을 맺을 때 Pod를 고르므로
    쏠림·새 Pod 무시를 주기적으로 다시 섞으려고. 대가: 교체 때 옛 Pod에 붙은 연결(특히 POST는 nginx가 재시도 안 함) → graceful shutdown·preStop에 맡기고 M4로 확인(5xx 0).
  - Host는 브라우저 값 그대로($http_host) + coupon-api SERVER_FORWARDHEADERSSTRATEGY=native → OAuth redirect_uri = http://localhost/login/oauth2/code/{제공자}.
    **X-Forwarded-For는 덧붙이지 않고 $remote_addr로 덮어쓴다**(맨 앞 입구라 브라우저가 보낸 값은 위조 가능 — 비로그인 검색 한도가 IP 기준).
    로컬에서 $remote_addr는 Docker Desktop 중계 주소(192.168.127.x)라 비로그인 전원이 한 한도를 나눠 씀. AWS에서 앞에 로드밸런서가 생기면 real_ip(set_real_ip_from)로 바꿀 것.
  - **상세 1초 캐시(D5 대신)**: `location ~ ^/api/coupons/[0-9]+$`만, proxy_cache_valid 200 1s, proxy_cache_lock(빈 캐시에 동시 요청 → 1개만 백엔드), use_stale updating,
    키 = 메서드 + 경로(응답이 회원과 무관해서 Authorization·쿠키 무시). Spring Security의 Cache-Control no-store는 proxy_ignore_headers로 **nginx 판단에서만** 무시 —
    브라우저에는 그대로 가서 브라우저는 캐시 안 함. 응답 헤더 X-Cache-Status(MISS/HIT). **nginx 캐시 시간은 초 단위라 실제로는 1~2초 묵을 수 있다**(1.2초 뒤에도 HIT 확인).
  - WebSocket: Upgrade/Connection(map $http_upgrade), proxy_read/send_timeout 1h, Origin은 그대로 넘겨 채팅 서버가 검사(APP_WEBCHAT_ALLOWEDORIGINS=http://localhost).
  - Pod: nginx(uid 101), readOnlyRootFilesystem + emptyDir /tmp(pid)·/var/cache/nginx(캐시·임시, 64Mi), 32Mi/128Mi.
  - ⚠ 이미지가 백엔드를 Service 이름으로 가리켜서 **클러스터 밖 docker run으로는 안 뜬다**(nginx가 기동 때 proxy_pass 이름을 못 풀면 멈춤).
  - OAuth 콘솔에 `http://localhost/login/oauth2/code/{kakao|naver|google}` 추가 등록 필요(기존 8080 콜백은 bootRun 개발용으로 그대로 둠).
- **ShedLock (8-5, 2026-11-27)**: 서버가 여러 대(active-active, rolling update 중 옛·새 Pod가 함께 도는 순간 포함)여도 coupon-api @Scheduled는 한 대에서만.
  shedlock-spring + shedlock-provider-jdbc-template **6.10.0**(6.x = Spring 6 / Boot 3.5, 7.x는 Spring 7 / Boot 4). 설정 global/config/SchedulingConfig.
  - 정체: DB 락(FOR UPDATE)이 아니라 shedlock 표(V10)의 작업 이름별 줄 하나 — "lock_until까지 내가 함". 잡기 = 그 줄을 UPDATE 한 번(몇 ms),
    실행 중에는 DB에 걸린 잠금이 없어 발급·조회·다른 작업에 영향 없음. 진 서버는 기다리지 않고 이번 차례를 건너뛴다.
  - 저장소 PostgreSQL(두 작업이 이미 DB를 쓰고, Redis 장애 중에도 타임아웃 정리는 돌아야 함), usingDbTime(판정 시계 = DB, Pod 시계 차이 무관).
    컬럼은 ShedLock 문서 PostgreSQL 정의 그대로(TIMESTAMP — usingDbTime이 UTC로 씀).
  | 작업 (잠금 이름) | 주기 | lock-at-least-for / most-for |
  |---|---|---|
  | CouponStockReconcileScheduler (coupon-stock-reconcile) | 10분 | 9분 / 9분 |
  | LlmRequestTimeoutScheduler (llm-request-timeout-sweep) | 30초 | 25초 / 25초 |
  least = 금방 끝나도 표시가 남아 늦게 깨어난 다른 서버가 또 돌리지 않음(주기보다 조금 짧게 → 다음 주기엔 풀림), most = 실행 중 Pod가 죽으면 풀리는 시간.
  설정 app.coupon.reconcile.lock-at-*, app.llm.timeout-sweep.{initial-delay, lock-at-*} (환경변수 없음). 두 작업 모두 원래 두 번 돌아도 데이터는 안전 —
  ShedLock은 중복 WARN·헛도는 조회를 없애고, 앞으로 생길 "두 번 돌면 안 되는" 작업의 규칙을 깔아 둔 것.
  - ⚠ **shedlock 줄을 DELETE 하지 말 것**: ShedLock은 "이 이름의 줄은 만들었다"를 메모리에 기억하고 이후 UPDATE만 한다 → 줄이 없으면 UPDATE 0행 = "남이 잡음"으로 보고
    그 서버는 재시작 전까지 작업을 계속 건너뛴다(테스트에서 실제로 겪음). 풀려면 lock_until을 과거로 UPDATE.
  - 관리자 API(GET .../reconciliation)·LlmRequestTimeouts.sweep() 직접 호출은 잠금과 무관(@SchedulerLock은 스케줄러 메서드에만).
  - 테스트 SchedulerLockTest: 스케줄러를 켠 별도 컨텍스트(자동 실행은 initial-delay 1시간으로 미룸), ShedLock 프록시 메서드를 두 스레드에서 불러 두 서버를 흉내 —
    실행 중이면 건너뜀(기다리지 않음)·least 동안 재실행 없음(25초/540초 확인)·만료 후 재실행·작업끼리 독립·locked_by(호스트 이름 = Pod 이름).
- **여러 대 (8-5, 2026-11-27)**: coupon-api·web-chat-service replicas 2 (llm-service·mcp-server·gateway는 1대 그대로).
  - 장애(갑자기 죽음) = 남은 Pod가 받고 Kubernetes가 새로 띄움 / 배포(계획) = 두 대 모두 바꿔야 해서 한 대씩(rolling update). 같은 active-active 구조의 두 쓰임.
  - strategy maxSurge 1 / maxUnavailable 0: 새 Pod가 Ready가 되기 전엔 옛 Pod를 끄지 않음 → 교체 중에도 받을 수 있는 Pod ≥ 2(잠깐 3).
  - 종료 순서: Kubernetes는 "Service에서 빼기"와 SIGTERM을 **동시에** 한다 → preStop sleep 10초(Kubernetes 자체 sleep, 1.30+, 셸 불필요)로 빠진 사실이
    퍼질 때까지 평소처럼 받기 → Spring server.shutdown graceful(Boot 3.4+ 기본이지만 명시) + spring.lifecycle.timeout-per-shutdown-phase 20s
    (처리 중 요청·Kafka 현재 메시지 마무리 + 오프셋 커밋, 파티션은 다른 Pod로) → terminationGracePeriodSeconds 45(= 10 + 20 + 여유, 넘으면 SIGKILL).
  - 종료 코드 143(128 + SIGTERM)은 Java의 정상 종료라 Kubernetes가 "Error"로 표시해도 문제 아님. 삭제 → 사라질 때까지 preStop 있음 약 18초 / 없음 8~13초.
  - **실험: preStop 없이도 실패 0** (부하 4동시 × 40초 중 Pod 삭제 2회). 로컬은 노드가 하나라 kube-proxy 규칙이 SIGTERM보다 먼저 바뀐 것으로 본다.
    노드가 여럿이거나 앞에 AWS 로드밸런서(대상 해제에 수 초)가 있으면 이 간격이 커진다 → preStop은 유지, AWS 때 다시 비교.
    (8-5 당시 nginx는 upstream keepalive가 없어 요청마다 새 연결이라 연결이 옛 Pod에 붙는 문제가 없었다 → 2026-11-28 포트 고갈 때문에 keepalive로 바꿈,
    keepalive + rolling update도 M4에서 5xx 0 — "게이트웨이 (8-4)"의 백엔드 연결 재사용 메모)
  - WebSocket은 몇 시간짜리라 graceful로 기다릴 수 없다 → 종료 때 닫히고 브라우저 자동 재연결(D4)로 살아 있는 Pod에. 저장 대기열은 꺼지기 전 저장(D6).
  - PodDisruptionBudget minAvailable 1 (base/disruption-budgets.yaml): drain·업그레이드 같은 계획된 중단에서 두 대 동시 중단 방지. 로컬(노드 1개)에선 효과 적음, AWS용.
  - Kafka: coupon-issue-requests 파티션 3 / Pod 2 × concurrency 3 = 6 → 3개는 대기(정상). llm-results 컨슈머도 Pod마다 1개 → 하나는 대기.
  - **이 PC(i5-8250U 노트북, 4코어 1.6GHz)는 기동이 느리다**: 부하 없이 앱 47~60초, coupon-api 부하 중 100~120초 → startup probe 2초 × 60(120초)에 걸려 재시작 →
    coupon-api만 × 150(300초). rolling update 전체가 2~4분 걸리므로 종료 실험은 rollout이 아니라 "부하 중 Pod 하나 삭제"로 했다.
  - ShedLock 확인: SELECT … FROM shedlock — 2대에서 타임아웃 정리가 30초마다 한 Pod(locked_by)만. 사라진 Pod의 잠금은 lock_until이 지나면 다른 Pod가 이어받음.
