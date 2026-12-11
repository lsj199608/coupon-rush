"""HTTP 규칙 — 가짜 모델로 (몇 초 안에 끝남)."""

from __future__ import annotations

import threading

import numpy as np
import pytest
from fastapi.testclient import TestClient

from embedding_service.api import create_management_app, create_service_app
from embedding_service.service import ModelState

from .conftest import AUTH, TOKEN, FakeEmbedder


def metric(management: TestClient, line_prefix: str) -> float:
    body = management.get("/actuator/prometheus").text
    for line in body.splitlines():
        if line.startswith(line_prefix + " "):
            return float(line.split()[-1])
    raise AssertionError(f"지표 없음: {line_prefix}")


# ---------- 정상 ----------

def test_embeddings_returns_one_normalized_vector_per_text(client: TestClient):
    res = client.post("/internal/embeddings", json={"texts": ["커피", "아메리카노 쿠폰"], "kind": "passage"}, headers=AUTH)

    assert res.status_code == 200
    body = res.json()
    assert body["model"] == "fake-model"
    assert body["dim"] == 4
    assert len(body["vectors"]) == 2
    for v in body["vectors"]:
        assert len(v) == 4
        assert np.linalg.norm(v) == pytest.approx(1.0, abs=1e-5)


@pytest.mark.parametrize(("kind", "prefix"), [("query", "q: "), ("passage", "p: ")])
def test_kind_adds_model_prefix(client: TestClient, fake: FakeEmbedder, kind: str, prefix: str):
    client.post("/internal/embeddings", json={"texts": ["커피"], "kind": kind}, headers=AUTH)

    assert fake.received[-1] == [prefix + "커피"]


def test_unknown_fields_are_ignored(client: TestClient):
    res = client.post("/internal/embeddings", json={"texts": ["커피"], "kind": "query", "extra": 1}, headers=AUTH)

    assert res.status_code == 200


def test_max_batch_and_length_are_allowed(client: TestClient):
    res = client.post("/internal/embeddings", json={"texts": ["가" * 1000] * 32, "kind": "passage"}, headers=AUTH)

    assert res.status_code == 200
    assert len(res.json()["vectors"]) == 32


def test_info_returns_model_and_dim(client: TestClient):
    res = client.get("/internal/info", headers=AUTH)

    assert res.status_code == 200
    assert res.json() == {"model": "fake-model", "dim": 4}


def test_info_needs_token(client: TestClient):
    assert client.get("/internal/info").status_code == 401


def test_info_is_503_before_model_ready(service):
    res = TestClient(create_service_app(service, TOKEN)).get("/internal/info", headers=AUTH)

    assert res.status_code == 503
    assert res.json()["code"] == "MODEL_NOT_READY"


# ---------- 인증 ----------

@pytest.mark.parametrize("headers", [{}, {"X-Internal-Token": "wrong"}, {"X-Internal-Token": ""}])
def test_missing_or_wrong_token_is_401(client: TestClient, headers: dict):
    res = client.post("/internal/embeddings", json={"texts": ["커피"], "kind": "query"}, headers=headers)

    assert res.status_code == 401
    assert res.json()["code"] == "UNAUTHORIZED"


def test_token_is_checked_before_body(client: TestClient):
    # 깨진 본문이어도 토큰이 틀리면 401 (본문을 읽기 전에 막는다)
    res = client.post("/internal/embeddings", content=b"{not json", headers={"Content-Type": "application/json"})

    assert res.status_code == 401


def test_probes_do_not_need_token(client: TestClient):
    assert client.get("/livez").status_code == 200
    assert client.get("/readyz").status_code == 200


# ---------- 입력 검증 ----------

@pytest.mark.parametrize("body", [
    {"texts": [], "kind": "query"},                       # 빈 목록
    {"texts": ["가"] * 33, "kind": "query"},              # 33개
    {"texts": ["가" * 1001], "kind": "query"},            # 1001자
    {"texts": [""], "kind": "query"},                     # 빈 글
    {"texts": ["   "], "kind": "query"},                  # 공백만
    {"texts": ["커피"], "kind": "document"},              # 모르는 kind
    {"texts": ["커피"]},                                   # kind 없음
    {"texts": "커피", "kind": "query"},                   # 목록이 아님
    {"texts": [1], "kind": "query"},                      # 글이 아님
])
def test_invalid_body_is_400(client: TestClient, body: dict):
    res = client.post("/internal/embeddings", json=body, headers=AUTH)

    assert res.status_code == 400
    assert res.json() == {"code": "INVALID_INPUT", "message": "입력값이 올바르지 않습니다."}


def test_malformed_json_is_400(client: TestClient):
    res = client.post("/internal/embeddings", content=b"{not json",
                      headers={**AUTH, "Content-Type": "application/json"})

    assert res.status_code == 400
    assert res.json()["code"] == "INVALID_INPUT"


# ---------- 모델 준비 상태 ----------

def test_before_model_ready_requests_and_readyz_are_503(service):
    client = TestClient(create_service_app(service, TOKEN))  # mark_ready 안 함 = LOADING

    res = client.post("/internal/embeddings", json={"texts": ["커피"], "kind": "query"}, headers=AUTH)
    assert res.status_code == 503
    assert res.json()["code"] == "MODEL_NOT_READY"
    assert client.get("/readyz").status_code == 503
    assert client.get("/livez").status_code == 200  # 읽는 중엔 살아 있음 (재시작하면 처음부터 다시 읽게 됨)


def test_background_load_warms_up_then_becomes_ready(service):
    fake = FakeEmbedder()
    service.load_in_background(lambda: fake).join(timeout=5)

    assert service.state is ModelState.READY
    assert fake.received == [["q: 준비"]]  # 연습 계산 1번


def test_failed_load_makes_livez_503(service):
    def broken():
        raise OSError("다운로드 실패")

    service.load_in_background(broken).join(timeout=5)
    client = TestClient(create_service_app(service, TOKEN))

    assert service.state is ModelState.FAILED
    assert client.get("/livez").status_code == 503   # Kubernetes 가 Pod 를 다시 띄우게
    assert client.get("/readyz").status_code == 503


def test_unexpected_error_is_500_with_error_format(ready_service, fake):
    def explode(texts):
        raise RuntimeError("boom")

    fake.encode = explode
    client = TestClient(create_service_app(ready_service, TOKEN), raise_server_exceptions=False)

    res = client.post("/internal/embeddings", json={"texts": ["커피"], "kind": "query"}, headers=AUTH)
    assert res.status_code == 500
    assert res.json()["code"] == "INTERNAL_ERROR"


def test_concurrent_requests_all_succeed(client: TestClient):
    results: list[int] = []

    def call(i: int):
        res = client.post("/internal/embeddings", json={"texts": [f"글 {i}"], "kind": "query"}, headers=AUTH)
        results.append(res.status_code)

    threads = [threading.Thread(target=call, args=(i,)) for i in range(16)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    assert results == [200] * 16


# ---------- 관리 포트 ----------

def test_management_health(management: TestClient):
    res = management.get("/actuator/health")

    assert res.status_code == 200
    assert res.json() == {"status": "UP"}


def test_management_health_is_503_while_loading(service):
    res = TestClient(create_management_app(service)).get("/actuator/health")

    assert res.status_code == 503
    assert res.json() == {"status": "OUT_OF_SERVICE"}


def test_metrics_exist_from_startup_with_zero(management: TestClient):
    # 카운터는 기동 때 모든 태그 값으로 미리 만든다 (0이 보이고 increase() 첫 1건 누락이 없게)
    for outcome in ("success", "invalid", "unauthorized", "not_ready", "error"):
        assert metric(management, f'embedding_requests_total{{outcome="{outcome}"}}') == 0
    for kind in ("query", "passage"):
        assert metric(management, f'embedding_texts_total{{kind="{kind}"}}') == 0
        assert metric(management, f'embedding_duration_seconds_count{{kind="{kind}"}}') == 0


def test_metrics_count_outcomes(client: TestClient, management: TestClient):
    client.post("/internal/embeddings", json={"texts": ["a", "b", "c"], "kind": "passage"}, headers=AUTH)
    client.post("/internal/embeddings", json={"texts": [], "kind": "query"}, headers=AUTH)
    client.post("/internal/embeddings", json={"texts": ["a"], "kind": "query"})

    assert metric(management, 'embedding_requests_total{outcome="success"}') == 1
    assert metric(management, 'embedding_requests_total{outcome="invalid"}') == 1
    assert metric(management, 'embedding_requests_total{outcome="unauthorized"}') == 1
    assert metric(management, 'embedding_texts_total{kind="passage"}') == 3
    assert metric(management, 'embedding_duration_seconds_count{kind="passage"}') == 1


def test_service_port_does_not_expose_metrics_or_docs(client: TestClient):
    # 지표·문서는 서비스 포트에 없다 (관리 포트만)
    for path in ("/actuator/prometheus", "/actuator/health", "/docs", "/openapi.json"):
        assert client.get(path).status_code == 404
