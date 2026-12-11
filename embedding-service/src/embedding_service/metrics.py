"""Prometheus 지표. 규칙(CLAUDE.md "지표"): 태그는 정해진 값만, 기동 때 모든 태그 값으로 미리 만든다."""

from __future__ import annotations

from prometheus_client import CollectorRegistry, Counter, Histogram
from prometheus_client.process_collector import ProcessCollector
from prometheus_client.platform_collector import PlatformCollector

KINDS = ("query", "passage")
OUTCOMES = ("success", "invalid", "unauthorized", "not_ready", "error")


class EmbeddingMetrics:
    def __init__(self, registry: CollectorRegistry | None = None) -> None:
        # 앱마다 자기 registry (테스트끼리 값이 섞이지 않게). 프로세스 메모리·CPU 는 컨테이너(Linux)에서만 값이 나온다.
        self.registry = registry or CollectorRegistry()
        ProcessCollector(registry=self.registry)
        PlatformCollector(registry=self.registry)

        self.requests = Counter(
            "embedding_requests", "임베딩 요청 수 (결과별)", ["outcome"], registry=self.registry
        )
        self.texts = Counter(
            "embedding_texts", "벡터로 바꾼 글 수", ["kind"], registry=self.registry
        )
        self.duration = Histogram(
            "embedding_duration_seconds",
            "모델 계산 시간 (요청 하나 = 묶음 하나)",
            ["kind"],
            buckets=(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0),
            registry=self.registry,
        )
        for outcome in OUTCOMES:
            self.requests.labels(outcome=outcome)
        for kind in KINDS:
            self.texts.labels(kind=kind)
            self.duration.labels(kind=kind)
