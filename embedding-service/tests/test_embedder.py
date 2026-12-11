"""실제 모델(ko-sroberta-multitask, ONNX) — 직접 짠 평균·정규화가 맞는지, 뜻이 가까운 글이 가깝게 나오는지.

처음 실행 때 모델을 받는다(Hugging Face 캐시, 약 420MB). 빼고 돌리기: pytest -m "not model"
"""

from __future__ import annotations

import numpy as np
import pytest

from embedding_service.embedder import KO_SROBERTA, OnnxEmbedder

pytestmark = pytest.mark.model


@pytest.fixture(scope="module")
def embedder() -> OnnxEmbedder:
    return OnnxEmbedder.load(KO_SROBERTA)


def encode(embedder: OnnxEmbedder, texts: list[str]) -> np.ndarray:
    return embedder.encode(texts)


def test_dimension_and_unit_length(embedder: OnnxEmbedder):
    vectors = encode(embedder, ["아메리카노 1+1 쿠폰", "운동화 50% 할인"])

    assert embedder.dim == 768
    assert vectors.shape == (2, 768)
    assert vectors.dtype == np.float32
    assert np.linalg.norm(vectors, axis=1) == pytest.approx([1.0, 1.0], abs=1e-5)


def test_model_name_includes_revision(embedder: OnnxEmbedder):
    # coupon-api 가 coupon_embeddings.model 에 기록 → 모델·버전이 바뀌면 다시 계산할 대상을 찾는다
    assert embedder.model_name == "jhgan/ko-sroberta-multitask@8fca7c9"


def test_no_prefix_for_this_model(embedder: OnnxEmbedder):
    assert dict(embedder.prefixes) == {"query": "", "passage": ""}


def test_same_text_gives_same_vector(embedder: OnnxEmbedder):
    a = encode(embedder, ["커피 할인"])[0]
    b = encode(embedder, ["커피 할인"])[0]

    assert np.allclose(a, b, atol=1e-6)


def test_padding_does_not_change_vector(embedder: OnnxEmbedder):
    # 짧은 글은 묶음 안의 긴 글에 맞춰 빈칸(padding)이 붙는다 — 평균에서 빈칸을 빼야 혼자 계산한 값과 같다 (③ 검증)
    alone = encode(embedder, ["커피"])[0]
    batched = encode(embedder, ["커피", "여름 한정 아이스 아메리카노 1+1 쿠폰 이벤트, 전국 매장에서 사용 가능 " * 3])[0]

    assert np.allclose(alone, batched, atol=1e-4)


def test_long_text_is_truncated_not_rejected(embedder: OnnxEmbedder):
    # 최대 128조각 — 쿠폰 설명(최대 500자)이 길면 뒤가 잘린다. 같은 앞부분이면 뒤가 달라도 벡터가 같다
    head = "아메리카노 1+1 쿠폰 " * 40
    a = encode(embedder, [head + "끝은 이렇게"])[0]
    b = encode(embedder, [head + "끝은 전혀 다르게 운동화 노트북 항공권"])[0]

    assert np.linalg.norm(a) == pytest.approx(1.0, abs=1e-5)
    assert np.allclose(a, b, atol=1e-5)


COUPONS = [
    "아메리카노 1+1 쿠폰", "카페라떼 반값 이벤트", "스타벅스 음료 쿠폰",
    "러닝화 30% 할인 쿠폰", "운동화 50% 할인",
    "노트북 특가 쿠폰",
    "치킨 배달 3천원 할인", "피자 한 판 무료 쿠폰",
    "CGV 관람권 1+1", "뮤지컬 티켓 20% 할인",
    "제주 항공권 특가", "호텔 숙박 30% 할인",
]


@pytest.mark.parametrize(("question", "expected"), [
    ("커피", {"아메리카노 1+1 쿠폰", "카페라떼 반값 이벤트", "스타벅스 음료 쿠폰"}),
    ("신발", {"러닝화 30% 할인 쿠폰", "운동화 50% 할인"}),
    ("야식", {"치킨 배달 3천원 할인", "피자 한 판 무료 쿠폰"}),
    ("영화", {"CGV 관람권 1+1"}),
    ("여행", {"제주 항공권 특가", "호텔 숙박 30% 할인"}),
])
def test_related_events_rank_on_top(embedder: OnnxEmbedder, question: str, expected: set[str]):
    # 이 기능의 핵심: 글자가 달라도 뜻이 가까운 쿠폰이 맨 위에 온다 (벡터 길이 1 → 내적 = 코사인 유사도)
    # 모델 비교(2026-12-11)에 쓴 12문항 중 일부. 기준값 정하기는 E4 평가 세트에서.
    q = encode(embedder, [question])[0]
    scores = encode(embedder, COUPONS) @ q
    top = {COUPONS[i] for i in np.argsort(-scores)[: len(expected)]}

    assert top == expected
