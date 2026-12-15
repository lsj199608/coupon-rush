"""의미 검색 기준값 평가 (7단계 E4).

평가 세트(coupon-search-eval.json)의 쿠폰·검색어를 실제 모델로 벡터로 바꾸고, 기준값을 바꿔 가며
"찾은 비율(recall)·맞은 비율(precision)·정답 없는 검색어에 나온 수"를 잰다. 결과는 report.md.

coupon-api 와 같은 규칙으로 잰다 — DB·coupon-api 없이 같은 숫자:
- 쿠폰 글 = 이름 + "\\n" + 설명 (CouponEmbeddingRepository.CouponText.text)
- 검색어 글 = 검색 단어를 공백으로 이음 (SemanticCouponMatcher). 여기서는 AI 가 뽑았다고 보고 검색어의 단어 그대로
- 뜻 점수 = 1 − 코사인 거리 = 내적 (벡터 길이 1)
- 하이브리드 = 키워드 일치(모든 단어가 이름·설명에, 대소문자 무시 — AI 조건과 같은 ALL) OR 뜻 점수 ≥ 기준값

실행: cd embedding-service; python -m uv run python eval/evaluate.py
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np

from embedding_service.embedder import KO_SROBERTA, OnnxEmbedder

HERE = Path(__file__).parent
THRESHOLDS = [round(0.20 + 0.01 * i, 2) for i in range(41)]   # 0.20 ~ 0.60
SHOWN = [0.25, 0.28, 0.30, 0.32, 0.35, 0.38, 0.40, 0.45, 0.50]  # 검색어별 표에 쓸 값


def coupon_text(c: dict) -> str:
    return c["name"] if not c.get("description") else c["name"] + "\n" + c["description"]


def keyword_hits(query: str, coupons: list[dict]) -> set[str]:
    words = [w.lower() for w in query.split()]
    hits = set()
    for c in coupons:
        text = coupon_text(c).lower()
        if all(w in text for w in words):
            hits.add(c["id"])
    return hits


def measure(results: dict[str, set[str]], queries: list[dict]) -> dict:
    """검색어 평균이 아니라 전체 합으로 — 정답이 많은 넓은 검색어가 더 무겁게"""
    found = relevant = shown = correct = 0
    none_noise = 0
    for q in queries:
        rel = set(q["relevant"])
        got = results[q["query"]]
        if not rel:
            none_noise += len(got)
            continue
        found += len(got & rel)
        relevant += len(rel)
        shown += len(got)
        correct += len(got & rel)
    recall = found / relevant if relevant else 0.0
    precision = correct / shown if shown else 1.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0
    return {"recall": recall, "precision": precision, "f1": f1, "none_noise": none_noise}


def main() -> int:
    data = json.loads((HERE / "coupon-search-eval.json").read_text(encoding="utf-8"))
    coupons, queries = data["coupons"], data["queries"]
    ids = [c["id"] for c in coupons]
    names = {c["id"]: c["name"] for c in coupons}

    embedder = OnnxEmbedder.load(KO_SROBERTA)
    coupon_vectors = embedder.encode([coupon_text(c) for c in coupons])
    query_vectors = embedder.encode([q["query"] for q in queries])
    scores = query_vectors @ coupon_vectors.T   # [검색어, 쿠폰]

    keyword = {q["query"]: keyword_hits(q["query"], coupons) for q in queries}

    def semantic_at(t: float) -> dict[str, set[str]]:
        return {q["query"]: {ids[j] for j in np.nonzero(scores[i] >= t)[0]} for i, q in enumerate(queries)}

    rows = []
    for t in THRESHOLDS:
        sem = semantic_at(t)
        hybrid = {k: sem[k] | keyword[k] for k in sem}
        rows.append((t, measure(sem, queries), measure(hybrid, queries)))
    kw = measure(keyword, queries)

    best = max(rows, key=lambda r: (r[2]["f1"], -r[0]))

    out = ["# 의미 검색 기준값 평가 (7단계 E4)", "",
           f"모델 `{embedder.model_name}`, 쿠폰 {len(coupons)}개 × 검색어 {len(queries)}개 "
           f"(정답 없는 검색어 {sum(1 for q in queries if not q['relevant'])}개). `eval/evaluate.py` 가 만든 파일.", "",
           "- 찾은 비율 = 정답 중 결과에 나온 비율, 맞은 비율 = 결과 중 정답 비율 (정답 없는 검색어는 빼고 셈)",
           "- 엉뚱한 결과 = 정답이 없는 검색어에 나온 쿠폰 수 (0이어야 좋음)",
           "- 하이브리드 = 키워드 일치 OR 뜻 점수 ≥ 기준값 (실제 검색과 같은 방식)", "",
           f"**키워드만**: 찾은 비율 {kw['recall']:.2f}, 맞은 비율 {kw['precision']:.2f}, F1 {kw['f1']:.2f}, 엉뚱한 결과 {kw['none_noise']}", "",
           f"**하이브리드 F1 최대**: 기준값 {best[0]:.2f} (찾은 {best[2]['recall']:.2f} · 맞은 {best[2]['precision']:.2f} · F1 {best[2]['f1']:.2f} · 엉뚱한 {best[2]['none_noise']})", "",
           "## 기준값별", "",
           "| 기준값 | 뜻만 찾은 | 뜻만 맞은 | 하이브리드 찾은 | 하이브리드 맞은 | 하이브리드 F1 | 엉뚱한 결과 |",
           "|---|---|---|---|---|---|---|"]
    for t, s, h in rows:
        mark = " ◀" if t == best[0] else ""
        out.append(f"| {t:.2f}{mark} | {s['recall']:.2f} | {s['precision']:.2f} | {h['recall']:.2f} | {h['precision']:.2f} | {h['f1']:.2f} | {h['none_noise']} |")

    out += ["", "## 검색어별 점수 (정답 = ✓, 높은 순 상위 8개)", ""]
    for i, q in enumerate(queries):
        rel = set(q["relevant"])
        order = np.argsort(-scores[i])[:8]
        cells = []
        for j in order:
            mark = "✓" if ids[j] in rel else ("키" if ids[j] in keyword[q["query"]] else "")
            cells.append(f"{scores[i][j]:.3f} {names[ids[j]]}{(' ' + mark) if mark else ''}")
        missed = [f"{names[r]} {scores[i][ids.index(r)]:.3f}" for r in rel if r not in {ids[j] for j in order}]
        out.append(f"**{q['query']}** ({q['kind']}, 정답 {len(rel)}) — " + " · ".join(cells)
                   + (f" — 8위 밖 정답: {', '.join(missed)}" if missed else ""))
        out.append("")

    out += ["## 기준값별 검색어 결과 수 (하이브리드, 맞은 수/나온 수/정답 수)", "",
            "| 검색어 | " + " | ".join(f"{t:.2f}" for t in SHOWN) + " |",
            "|---|" + "---|" * len(SHOWN)]
    sem_by_t = {t: semantic_at(t) for t in SHOWN}
    for q in queries:
        rel = set(q["relevant"])
        cells = []
        for t in SHOWN:
            got = sem_by_t[t][q["query"]] | keyword[q["query"]]
            cells.append(f"{len(got & rel)}/{len(got)}/{len(rel)}")
        out.append(f"| {q['query']} | " + " | ".join(cells) + " |")

    (HERE / "report.md").write_text("\n".join(out) + "\n", encoding="utf-8")
    print(f"키워드만 F1 {kw['f1']:.2f} / 하이브리드 F1 최대 {best[2]['f1']:.2f} @ {best[0]:.2f} → eval/report.md")
    return 0


if __name__ == "__main__":
    sys.exit(main())
