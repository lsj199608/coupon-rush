"""업무 흐름: 모델 준비 상태, 모델별 접두어, 계산·지표. 입구(api.py)는 HTTP 만 다룬다."""

from __future__ import annotations

import logging
import threading
import time
from collections.abc import Callable
from enum import Enum

from .embedder import Embedder
from .metrics import EmbeddingMetrics

log = logging.getLogger(__name__)

# kind(query·passage)는 부르는 쪽이 고르고, 글 앞에 붙일 말(접두어)은 모델이 정한다 (embedder.prefixes).
# 지금 모델(ko-sroberta)은 접두어가 없지만, e5 같은 모델로 바꿔도 coupon-api 는 그대로 kind 만 보내면 된다.


class ModelState(Enum):
    LOADING = "LOADING"
    READY = "READY"
    FAILED = "FAILED"


class ModelNotReadyError(Exception):
    pass


class EmbeddingService:
    def __init__(self, metrics: EmbeddingMetrics) -> None:
        self.metrics = metrics
        self._embedder: Embedder | None = None
        self.state = ModelState.LOADING

    @property
    def embedder(self) -> Embedder | None:
        return self._embedder

    def load_in_background(self, loader: Callable[[], Embedder]) -> threading.Thread:
        """기동 직후 뒤에서 모델을 읽는다. 다 읽고 연습 계산 1번 → READY (첫 요청이 느려지지 않게).

        실패하면 FAILED → /livez 가 503 → Kubernetes 가 Pod 를 다시 띄운다.
        """

        def run() -> None:
            started = time.perf_counter()
            try:
                embedder = loader()
                embedder.encode([embedder.prefixes["query"] + "준비"])
                self._embedder = embedder
                self.state = ModelState.READY
                log.info("모델 준비 완료: %s (dim=%d, %.1fs)", embedder.model_name, embedder.dim,
                         time.perf_counter() - started)
            except Exception:
                self.state = ModelState.FAILED
                log.exception("모델을 읽지 못했습니다")

        thread = threading.Thread(target=run, name="model-loader", daemon=True)
        thread.start()
        return thread

    def mark_ready(self, embedder: Embedder) -> None:
        self._embedder = embedder
        self.state = ModelState.READY

    def embed(self, texts: list[str], kind: str) -> list[list[float]]:
        embedder = self._embedder
        if self.state is not ModelState.READY or embedder is None:
            raise ModelNotReadyError()
        started = time.perf_counter()
        prefix = embedder.prefixes[kind]
        vectors = embedder.encode([prefix + t for t in texts])
        self.metrics.duration.labels(kind=kind).observe(time.perf_counter() - started)
        self.metrics.texts.labels(kind=kind).inc(len(texts))
        return vectors.tolist()
