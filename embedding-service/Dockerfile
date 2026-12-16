# embedding-service 이미지 (7단계 E5). 빌드 컨텍스트는 embedding-service/
#   docker build -t coupon-rush/embedding-service:local embedding-service   (저장소 루트에서)
#
# 1단계: 라이브러리 → 모델 → 우리 코드 순서 (잘 안 바뀌는 것부터 — 코드만 고치면 모델 약 420MB 를 다시 받지 않는다)
FROM python:3.12-slim-trixie AS build
# uv 버전은 pyproject.toml 의 uv_build 범위(0.13.x)와 맞춘다
RUN pip install --no-cache-dir uv==0.13.14
# 이미지의 Python 을 그대로 쓴다(따로 받지 않음). 캐시와 .venv 가 다른 파일시스템일 수 있어 링크 대신 복사
ENV UV_PYTHON_DOWNLOADS=never UV_LINK_MODE=copy UV_COMPILE_BYTECODE=1
WORKDIR /app

# ① 라이브러리: uv.lock 에 적힌 버전 그대로 (--frozen), 테스트 도구 없이 (--no-dev)
COPY pyproject.toml uv.lock ./
RUN uv sync --frozen --no-dev --no-install-project --no-cache

# ② 모델: 이름·버전·파일은 embedder.py 한 곳에만 적는다 → 그 파일만 먼저 넣어 읽는다 (embedder.py 를 고칠 때만 다시 받음)
ENV HF_HOME=/opt/huggingface
COPY src/embedding_service/embedder.py /tmp/model/embedder.py
RUN PYTHONPATH=/tmp/model .venv/bin/python -c "\
from embedder import KO_SROBERTA as m; \
from huggingface_hub import hf_hub_download as get; \
[get(m.repo, f, revision=m.revision) for f in (m.onnx_file, m.tokenizer_file)]"

# ③ 우리 코드: --no-editable 이라 .venv 안에 설치된다 (실행 이미지에 src 가 필요 없음)
COPY src ./src
RUN uv sync --frozen --no-dev --no-editable --no-cache

# 2단계: 실행 이미지 (uv·빌드 흔적 없음, root 아닌 사용자 — Java 서비스와 같은 uid)
FROM python:3.12-slim-trixie AS runtime
# upgrade: 기본 이미지에 아직 안 들어온 Debian 보안 수정판을 받는다 (2026-12-16 High 6 → openssl·glibc 5건 해결)
#   이 줄은 캐시되므로 새 수정판을 받으려면 docker build --pull --no-cache-filter runtime
RUN apt-get update \
    && apt-get upgrade -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 app
WORKDIR /app
# .venv 는 만든 경로(/app/.venv)와 같은 곳에 둬야 실행 스크립트가 동작한다
COPY --from=build /opt/huggingface /opt/huggingface
COPY --from=build /app/.venv /app/.venv
# HF_HUB_OFFLINE: 실행 중에는 Hugging Face 에 접속하지 않는다 — 모델이 이미지에 없으면 받지 않고 바로 실패
# ORT_DISABLE_TELEMETRY: ONNX Runtime 공식 빌드는 사용 정보를 Microsoft 로 보내는 게 기본값 → 끈다 (패키지의 Privacy.md)
ENV PATH=/app/.venv/bin:$PATH \
    HF_HOME=/opt/huggingface \
    HF_HUB_OFFLINE=1 \
    ORT_DISABLE_TELEMETRY=1 \
    PYTHONUNBUFFERED=1
USER app

# 8085 서비스 / 9085 관리(health·지표 — 호스트로 열지 않는다)
EXPOSE 8085 9085
# 모델을 다 읽어야 healthy. slim 이미지에 curl 이 없어 Python 으로 확인 (503 이면 urlopen 이 예외 → 실패)
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
    CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://localhost:8085/readyz', timeout=2)"]
# EMBEDDING_API_TOKEN 은 이미지에 넣지 않는다 — 없으면 기동 실패
ENTRYPOINT ["embedding-service"]
