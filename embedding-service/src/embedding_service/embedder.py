"""글 → 벡터 계산. sentence-transformers 없이 ONNX Runtime + tokenizers 만 쓴다 (PyTorch 를 설치하지 않으려고).

sentence-transformers 가 하던 일을 그대로 한다 (모델 저장소의 1_Pooling/config.json = mean pooling):
  ① 조각내기(최대 길이에서 자름, 묶음 안에서 길이 맞추기) ② 모델 통과 ③ 빈칸(padding)을 뺀 평균 ④ 길이 1로 정규화
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Protocol

import numpy as np


@dataclass(frozen=True)
class ModelSpec:
    """모델마다 다른 값. 바꾸면 coupon-api 의 coupon_embeddings 를 다시 채워야 한다 (model_name 에 버전이 들어감)."""

    repo: str
    revision: str            # 저장소 커밋 고정 — 저장소가 바뀌어도 벡터가 달라지지 않게
    dim: int
    tokenizer_file: str
    pad_token: str
    max_tokens: int          # sentence_bert_config.json 의 max_seq_length. 넘는 글은 뒤를 자른다
    prefixes: Mapping[str, str] = field(default_factory=lambda: {"query": "", "passage": ""})
    onnx_file: str = "onnx/model.onnx"

    @property
    def model_name(self) -> str:
        return f"{self.repo}@{self.revision[:7]}"


# 2026-12-11 비교 측정(검색어 12개)으로 선택: ko-sroberta 12/12, multilingual-e5-small 5/12, e5-base 6/12.
# 한국어 문장 유사도(KorNLI·KorSTS)로 학습, 검색어·문서 접두어 없음. 라이선스 표시 없음(학습·포트폴리오 용도).
KO_SROBERTA = ModelSpec(
    repo="jhgan/ko-sroberta-multitask",
    revision="8fca7c9c98c26599be0e14b9916b11a756a26f19",
    dim=768,
    tokenizer_file="tokenizer.json",
    pad_token="[PAD]",
    max_tokens=128,
)


class Embedder(Protocol):
    model_name: str
    dim: int
    prefixes: Mapping[str, str]   # kind(query·passage) → 글 앞에 붙일 말 (e5 계열은 "query: " 등, ko-sroberta 는 없음)

    def encode(self, texts: list[str]) -> np.ndarray:
        """texts 개수 × dim 행렬 (float32, 행마다 길이 1)."""
        ...


class OnnxEmbedder:
    def __init__(self, spec: ModelSpec, tokenizer, session) -> None:
        self.model_name = spec.model_name
        self.prefixes = spec.prefixes
        self._tokenizer = tokenizer
        self._session = session
        self._input_names = {i.name for i in session.get_inputs()}
        self.dim = int(session.get_outputs()[0].shape[-1])
        if self.dim != spec.dim:
            raise ValueError(f"모델 출력 크기 {self.dim} ≠ 설정 {spec.dim}")

    @classmethod
    def load(cls, spec: ModelSpec) -> OnnxEmbedder:
        # 무거운 import 는 실제 모델을 쓸 때만 (API 테스트는 가짜 Embedder 라 필요 없음)
        import onnxruntime
        from huggingface_hub import hf_hub_download
        from tokenizers import Tokenizer

        model_path = hf_hub_download(spec.repo, spec.onnx_file, revision=spec.revision)
        tokenizer_path = hf_hub_download(spec.repo, spec.tokenizer_file, revision=spec.revision)

        tokenizer = Tokenizer.from_file(tokenizer_path)
        tokenizer.enable_truncation(max_length=spec.max_tokens)
        pad_id = tokenizer.token_to_id(spec.pad_token)
        if pad_id is None:
            raise ValueError(f"토크나이저에 빈칸 토큰 {spec.pad_token} 이 없습니다")
        tokenizer.enable_padding(pad_id=pad_id, pad_token=spec.pad_token)

        session = onnxruntime.InferenceSession(model_path, providers=["CPUExecutionProvider"])
        return cls(spec, tokenizer, session)

    def encode(self, texts: list[str]) -> np.ndarray:
        encodings = self._tokenizer.encode_batch(texts)                       # ①
        input_ids = np.array([e.ids for e in encodings], dtype=np.int64)
        mask = np.array([e.attention_mask for e in encodings], dtype=np.int64)

        feeds = {"input_ids": input_ids, "attention_mask": mask}
        if "token_type_ids" in self._input_names:                              # 모델에 따라 요구 (한 문장이면 전부 0)
            feeds["token_type_ids"] = np.zeros_like(input_ids)
        hidden = self._session.run(None, feeds)[0]                             # ② (묶음, 조각, dim)

        weights = mask[:, :, None].astype(np.float32)                          # ③ 빈칸은 0 → 평균에서 빠짐
        summed = (hidden * weights).sum(axis=1)
        counts = np.clip(weights.sum(axis=1), 1e-9, None)
        vectors = summed / counts

        norms = np.linalg.norm(vectors, axis=1, keepdims=True)                 # ④
        return (vectors / np.clip(norms, 1e-12, None)).astype(np.float32)
