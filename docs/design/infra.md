# 인프라 — compose · 이미지

compose 구성, Kafka 설정, 서비스 이미지(8-1). Kubernetes는 [kubernetes.md](kubernetes.md), AWS는 [../aws-deploy.md](../aws-deploy.md).

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## compose · 이미지 · Kafka
- 이미지: pgvector/pgvector:pg17, redis:8.12-alpine(2026-11-26 7.4 → 8.12, 보안 검사), apache/kafka:3.9.1 (KRaft 단일 노드)
- Kafka 리스너 2개: PLAINTEXT://localhost:9092(호스트에서 실행하는 앱·도구용, 기존) + INTERNAL://kafka:29092(compose 네트워크 안 컨테이너용).
  컨테이너가 localhost:9092로 붙으면 자기 자신을 가리킨다. 호스트에는 29092를 열지 않는다.
- compose Kafka 힙 KAFKA_HEAP_OPTS -Xms256m -Xmx512m (2026-12-06, 클러스터와 같게 — 이미지 기본 1GB 라 컨테이너가 1.04GB → 0.40GB). 이 PC(15.5GB)는 메모리가 빠듯해
  `%USERPROFILE%.wslconfig` 에 [experimental] autoMemoryReclaim=gradual(Docker VM 이 쥔 리눅스 캐시를 Windows 에 돌려줌, 원본 .wslconfig.bak-20261206)도 넣었다 — PC 설정이라 git 에 없음.
- Kafka 데이터 위치는 KAFKA_LOG_DIRS=/var/lib/kafka/data (볼륨). 이미지 기본값 /tmp/kraft-combined-logs라서 7단계 전까지는 볼륨이 쓰이지 않아
  컨테이너를 다시 만들면 토픽·오프셋이 사라졌다 (재시작은 괜찮았음). 토픽은 각 앱이 기동 시 NewTopic으로 다시 만든다.
- Redis 데이터는 redis-data 볼륨(/data, 2026-12-17). 전에는 볼륨이 없어 컨테이너를 다시 만들면 재고·세션·사용량이 비었다. 저장은 기본 RDB 스냅샷이라
  강제 종료면 마지막 스냅샷 뒤의 변경은 잃을 수 있다(클러스터 Redis 는 AOF). `docker compose down` 은 볼륨을 남기고 `down -v` 는 지운다.
- 프로필 서비스(embedding·llm·monitoring)를 켰던 적이 있으면 `down` 에도 그 `--profile` 을 붙인다 — 안 붙이면 그 컨테이너만 남고 네트워크는 지워져
  다음 up 이 `network … not found` 로 실패한다(2026-12-17 embedding 으로 확인). 이미 그렇게 됐으면 `docker compose --profile embedding rm -f embedding-service` 후 다시 up.
- llm-service 컨테이너(`docker compose --profile llm up -d --build`): 빌드 컨텍스트 backend/, Dockerfile은 llm-service/Dockerfile,
  .dockerignore가 build·.gradle·coupon-api/src 제외. 환경변수는 LLM_*·Kafka·Redis만 넘기고 .env를 통째로 주지 않는다(비밀값 분리).
  포트를 열지 않는다. 호스트 bootRun과 동시에 켜지 않는다(같은 컨슈머 그룹).
  **계약(llm-contract)이나 llm-service 코드가 바뀌면 `--build`로 다시 빌드한다** — 2026-11-14 11-09 빌드 이미지가 EVENT_SEARCH를 몰라
  역직렬화 실패 → DLT → 결과 없음 → 검색이 매번 FALLBACK/TIMEOUT이 됐다 (로그: "not one of the values accepted for Enum class").

## 서비스 이미지 (8-1)
- **서비스 이미지 (8-1)**: 이름 `coupon-rush/{coupon-api|llm-service|mcp-server|web-chat-service|frontend}:local`, 빌드 명령은 README "서비스 이미지 빌드".
  백엔드 Dockerfile은 backend/{모듈}/Dockerfile, 컨텍스트 backend/, 네 개가 같은 모양: JDK에서 bootJar만(테스트 없음) → eclipse-temurin:21-jre-jammy + curl, uid 10001 app.
  settings.gradle이 모든 모듈을 include하므로 **모듈 build.gradle은 전부 COPY**(의존성 계층), 소스는 자기·의존 모듈만. 새 모듈을 추가하면 네 Dockerfile에 build.gradle COPY 한 줄씩.
  backend/.dockerignore는 build·.gradle·src/test 제외(예전엔 coupon-api/src도 뺐음).
  JRE 기본 이미지는 jammy 유지 — 2026-11-26 비교 jammy 0C/0H, noble 0C/0H, alpine 1C/2H.
  프론트: node:26-alpine에서 npm ci + npm run build → **nginx:alpine을 직접 비root로**(user 지시어 삭제, pid /tmp, /var/cache/nginx chown, 8080) —
  nginxinc/nginx-unprivileged:alpine은 9C/31H로 훨씬 많았다. nginx 단계에서 `apk upgrade`(zlib 1.4 수정판 — Critical 1 제거).
  이미지 스캔 결과(2026-11-26): 백엔드 4개는 spring-webmvc 2C(영향 없음, [../progress.md](../progress.md)의 보안 검사)만, 프론트는 High 2(libxml2·musl, 수정판 없음). 설정 frontend/nginx/default.conf(/healthz, /assets/ 1년 immutable, index.html no-cache, SPA try_files, server_tokens off).
  Docker HEALTHCHECK는 compose용이고 Kubernetes는 매니페스트 probe를 쓴다. mcp-server는 이미지 안에서도 127.0.0.1에만 열림 → 8-3에서 바꿈.

## 임베딩 서비스 이미지 (E5)
- `coupon-rush/embedding-service:local`, Dockerfile·컨텍스트 embedding-service/. python:3.12-slim-trixie 2단계: 만들기(uv 로 uv.lock 그대로 설치) → 실행(.venv·모델만 복사, uid 10001 app).
- **모델(약 420MB)을 이미지에 넣는다** — 기동 때 받으면 시작이 느리고 Hugging Face 가 멈추면 못 뜬다. 대신 이미지 1.35GB(압축 530MB).
- 순서는 라이브러리 → 모델 → 코드. 모델 이름·버전은 embedder.py 한 곳에만 두려고 그 파일만 먼저 COPY 해서 읽는다 → **embedder.py 를 고치면 모델을 다시 받는다**(약 3분), 다른 코드는 캐시 사용.
- HF_HUB_OFFLINE=1: 실행 중 다운로드 금지. ORT_DISABLE_TELEMETRY=1: ONNX Runtime 1.32 공식 빌드가 사용 정보를 Microsoft 로 보내는 기본값을 끔 (PC 에서 `uv run` 으로 띄울 때는 적용 안 됨).
- .venv 는 만든 경로와 같은 /app/.venv 에 둬야 한다(실행 스크립트에 경로가 박힘). .dockerignore 는 전부 빼고 pyproject.toml·uv.lock·src 만.
- HEALTHCHECK 는 8085 /readyz(모델을 다 읽어야 healthy), curl 이 없어 Python 으로. 토큰은 이미지에 넣지 않고 환경변수로.
- 실행 단계에서 `apt-get upgrade`(기본 이미지에 아직 없는 Debian 보안 수정판). 캐시되므로 새 수정판은 `docker build --pull --no-cache-filter runtime …` 으로 받는다(모델은 다시 받지 않음).
  스캔(2026-12-16): Critical 0, High 1(perl CVE-2026-148636 — 수정판 없음, 서비스가 쓰지 않음).
- compose(E5 ②): `embedding` 프로필(메모리 때문에 평소엔 안 뜸), 호스트의 coupon-api 가 부르므로 127.0.0.1:8085 만 연다. 관리 포트 9085 는 열지 않음(지표 수집은 E5 ④).
  토큰은 `:?` 대신 `:-` (꺼진 프로필까지 검사하므로) — 비어 있으면 서비스가 로그에 이유를 남기고 재시작을 반복한다. 호스트 `uv run` 과 동시에 켜지 않는다(같은 포트).
