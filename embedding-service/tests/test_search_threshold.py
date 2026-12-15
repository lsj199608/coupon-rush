"""의미 검색 기준값 지킴이 (7단계 E4) — coupon-api 의 min-similarity 에서 평가 세트 성적이 유지되는지.

모델·모델 버전·쿠폰 글 만드는 규칙이 바뀌면 이 테스트가 깨진다 → eval/evaluate.py 로 다시 재고
application.yml 의 app.embedding.search.min-similarity 를 다시 정한다 (docs/design/llm-features.md "기준값 평가").
"""

from __future__ import annotations

import importlib.util
import json
import re
from pathlib import Path

import pytest

from embedding_service.embedder import KO_SROBERTA, OnnxEmbedder

pytestmark = pytest.mark.model

ROOT = Path(__file__).resolve().parents[1]
APPLICATION_YML = ROOT.parent / "backend" / "coupon-api" / "src" / "main" / "resources" / "application.yml"

# 2026-12-15 측정 (0.32): 찾은 비율 0.73, 맞은 비율 0.49, 엉뚱한 결과 1 — 조금 여유를 둔 바닥
MIN_RECALL = 0.70
MIN_PRECISION = 0.45
MAX_NONE_NOISE = 1


def load_evaluate():
    spec = importlib.util.spec_from_file_location("coupon_search_evaluate", ROOT / "eval" / "evaluate.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def configured_min_similarity() -> float:
    text = APPLICATION_YML.read_text(encoding="utf-8")
    match = re.search(r"^\s+min-similarity:\s*([0-9.]+)", text, re.MULTILINE)
    assert match, "application.yml 에서 app.embedding.search.min-similarity 를 못 찾음"
    return float(match.group(1))


@pytest.fixture(scope="module")
def results():
    evaluate = load_evaluate()
    data = json.loads((ROOT / "eval" / "coupon-search-eval.json").read_text(encoding="utf-8"))
    coupons, queries = data["coupons"], data["queries"]
    ids = [c["id"] for c in coupons]

    embedder = OnnxEmbedder.load(KO_SROBERTA)
    scores = embedder.encode([q["query"] for q in queries]) @ embedder.encode([evaluate.coupon_text(c) for c in coupons]).T

    threshold = configured_min_similarity()
    keyword = {q["query"]: evaluate.keyword_hits(q["query"], coupons) for q in queries}
    hybrid = {q["query"]: keyword[q["query"]] | {ids[j] for j, s in enumerate(scores[i]) if s >= threshold}
              for i, q in enumerate(queries)}
    return evaluate.measure(keyword, queries), evaluate.measure(hybrid, queries)


def test_threshold_keeps_eval_scores(results):
    _, hybrid = results

    assert hybrid["recall"] >= MIN_RECALL
    assert hybrid["precision"] >= MIN_PRECISION
    assert hybrid["none_noise"] <= MAX_NONE_NOISE


def test_semantic_finds_much_more_than_keywords(results):
    keyword, hybrid = results

    assert hybrid["recall"] >= keyword["recall"] + 0.3
