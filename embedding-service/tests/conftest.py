"""API 테스트용 가짜 모델 — 실제 모델 없이 빠르게 HTTP 규칙만 검사한다 (coupon-api 테스트의 fake 제공자와 같은 생각)."""

from __future__ import annotations

import numpy as np
import pytest
from fastapi.testclient import TestClient

from embedding_service.api import TOKEN_HEADER, create_management_app, create_service_app
from embedding_service.metrics import EmbeddingMetrics
from embedding_service.service import EmbeddingService

TOKEN = "test-embedding-token"
AUTH = {TOKEN_HEADER: TOKEN}


class FakeEmbedder:
    model_name = "fake-model"
    dim = 4
    prefixes = {"query": "q: ", "passage": "p: "}  # 접두어를 붙이는 규칙을 검사하려고 일부러 둔다 (실제 모델은 없음)

    def __init__(self) -> None:
        self.received: list[list[str]] = []

    def encode(self, texts: list[str]) -> np.ndarray:
        self.received.append(list(texts))
        rows = [[float(len(t)), 1.0, 0.0, 0.0] for t in texts]
        vectors = np.array(rows, dtype=np.float32)
        return vectors / np.linalg.norm(vectors, axis=1, keepdims=True)


@pytest.fixture
def service() -> EmbeddingService:
    return EmbeddingService(EmbeddingMetrics())


@pytest.fixture
def fake() -> FakeEmbedder:
    return FakeEmbedder()


@pytest.fixture
def ready_service(service: EmbeddingService, fake: FakeEmbedder) -> EmbeddingService:
    service.mark_ready(fake)
    return service


@pytest.fixture
def client(ready_service: EmbeddingService) -> TestClient:
    return TestClient(create_service_app(ready_service, TOKEN), raise_server_exceptions=False)


@pytest.fixture
def management(ready_service: EmbeddingService) -> TestClient:
    return TestClient(create_management_app(ready_service))
