"""HTTP 입구 — 서비스 포트(임베딩 API + probe)와 관리 포트(health·지표) 두 앱.

관리 포트 경로는 Spring 앱과 같게(/actuator/health, /actuator/prometheus) — Prometheus·PodMonitor 설정을 그대로 쓰려고.
에러 응답은 다른 앱과 같은 {"code","message"}.
"""

from __future__ import annotations

import hmac
import logging
from typing import Annotated, Literal

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response
from prometheus_client import CONTENT_TYPE_LATEST, generate_latest
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from .service import EmbeddingService, ModelNotReadyError, ModelState

log = logging.getLogger(__name__)

TOKEN_HEADER = "X-Internal-Token"
MAX_TEXTS = 32
MAX_TEXT_LENGTH = 1000

Text = Annotated[str, StringConstraints(min_length=1, max_length=MAX_TEXT_LENGTH, pattern=r"\S")]


class EmbeddingRequest(BaseModel):
    model_config = ConfigDict(extra="ignore")  # 필드는 추가만 — 모르는 필드는 무시 (메시지 계약 규칙과 같게)

    texts: list[Text] = Field(min_length=1, max_length=MAX_TEXTS)
    kind: Literal["query", "passage"]


class ModelInfo(BaseModel):
    model: str
    dim: int


class EmbeddingResponse(BaseModel):
    model: str
    dim: int
    vectors: list[list[float]]


def error(status: int, code: str, message: str) -> JSONResponse:
    return JSONResponse(status_code=status, content={"code": code, "message": message})


def create_service_app(service: EmbeddingService, api_token: str) -> FastAPI:
    app = FastAPI(title="embedding-service", docs_url=None, redoc_url=None, openapi_url=None)
    metrics = service.metrics
    expected = api_token.encode()

    @app.middleware("http")
    async def internal_token(request: Request, call_next):
        # /internal/** 는 서비스 간 호출만 — 본문을 읽기 전에 막는다 (coupon-api InternalServiceAuthenticationFilter 와 같은 자리)
        if request.url.path.startswith("/internal/"):
            given = request.headers.get(TOKEN_HEADER, "").encode()
            if not hmac.compare_digest(given, expected):
                metrics.requests.labels(outcome="unauthorized").inc()
                return error(401, "UNAUTHORIZED", "서비스 토큰이 없거나 올바르지 않습니다.")
        return await call_next(request)

    @app.exception_handler(RequestValidationError)
    async def invalid_input(request: Request, exc: RequestValidationError):
        if request.url.path.startswith("/internal/"):
            metrics.requests.labels(outcome="invalid").inc()
        return error(400, "INVALID_INPUT", "입력값이 올바르지 않습니다.")

    @app.exception_handler(ModelNotReadyError)
    async def not_ready(request: Request, exc: ModelNotReadyError):
        metrics.requests.labels(outcome="not_ready").inc()
        return error(503, "MODEL_NOT_READY", "모델을 준비하는 중입니다. 잠시 후 다시 시도하세요.")

    @app.exception_handler(Exception)
    async def unexpected(request: Request, exc: Exception):
        log.exception("임베딩 처리 실패")
        metrics.requests.labels(outcome="error").inc()
        return error(500, "INTERNAL_ERROR", "서버 오류가 발생했습니다.")

    @app.post("/internal/embeddings")
    def embeddings(body: EmbeddingRequest) -> EmbeddingResponse:
        # def(동기) → FastAPI 스레드풀에서 실행. 모델 계산(CPU)이 이벤트 루프를 막지 않는다.
        vectors = service.embed(body.texts, body.kind)
        metrics.requests.labels(outcome="success").inc()
        embedder = service.embedder
        return EmbeddingResponse(model=embedder.model_name, dim=embedder.dim, vectors=vectors)

    @app.get("/internal/info")
    def info() -> ModelInfo:
        # coupon-api 채우기 스케줄러가 "지금 모델"을 묻는다 → 저장된 벡터의 model 과 다르면 다시 계산
        embedder = service.embedder
        if service.state is not ModelState.READY or embedder is None:
            raise ModelNotReadyError()
        return ModelInfo(model=embedder.model_name, dim=embedder.dim)

    @app.get("/livez")
    def livez():
        if service.state is ModelState.FAILED:
            return JSONResponse(status_code=503, content={"status": "DOWN"})
        return {"status": "UP"}

    @app.get("/readyz")
    def readyz():
        if service.state is not ModelState.READY:
            return JSONResponse(status_code=503, content={"status": "OUT_OF_SERVICE"})
        return {"status": "UP"}

    return app


def create_management_app(service: EmbeddingService) -> FastAPI:
    app = FastAPI(title="embedding-service-management", docs_url=None, redoc_url=None, openapi_url=None)

    @app.get("/actuator/health")
    def health():
        status = {ModelState.READY: "UP", ModelState.LOADING: "OUT_OF_SERVICE", ModelState.FAILED: "DOWN"}[service.state]
        return JSONResponse(status_code=200 if status == "UP" else 503, content={"status": status})

    @app.get("/actuator/prometheus")
    def prometheus():
        return Response(generate_latest(service.metrics.registry), media_type=CONTENT_TYPE_LATEST)

    return app
