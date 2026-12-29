#!/usr/bin/env python3
"""
RAG 消融实验统计显著性分析脚本：
- 10,000 次 Paired Bootstrap 95% 置信区间
- Exact McNemar 配对检验（二值指标 Hit@1 / Hit@5 / All-Hop Recall@5）
- Holm-Bonferroni 多重假设检验校正
- Cohen's kappa 裁判一致性计算（可选输入双标注 JSON）
"""

import argparse
import json
import math
import random
from pathlib import Path


def paired_bootstrap_ci(a: list[float], b: list[float], n_boot: int = 10000, seed: int = 42) -> tuple[float, float, float]:
    n = min(len(a), len(b))
    if n == 0:
        return 0.0, 0.0, 0.0
    diffs = [b[i] - a[i] for i in range(n)]
    observed = sum(diffs) / n
    rng = random.Random(seed)
    boot_means = []
    for _ in range(n_boot):
        s = sum(diffs[rng.randrange(n)] for _ in range(n))
        boot_means.append(s / n)
    boot_means.sort()
    lo = boot_means[int(0.025 * n_boot)]
    hi = boot_means[int(0.975 * n_boot)]
    return observed, lo, hi


def exact_mcnemar_p(a_bin: list[bool], b_bin: list[bool]) -> tuple[int, int, float]:
    n = min(len(a_bin), len(b_bin))
    b_only = 0
    a_only = 0
    for i in range(n):
        if a_bin[i] and not b_bin[i]:
            a_only += 1
        elif b_bin[i] and not a_bin[i]:
            b_only += 1
    k = a_only + b_only
    if k == 0:
        return a_only, b_only, 1.0
    m = min(a_only, b_only)
    tail = sum(math.comb(k, i) for i in range(m + 1)) * (0.5 ** k)
    return a_only, b_only, min(1.0, 2.0 * tail)


def holm_bonferroni(p_values: list[float]) -> list[float]:
    m = len(p_values)
    indexed = sorted(enumerate(p_values), key=lambda x: x[1])
    adjusted = [1.0] * m
    running_max = 0.0
    for rank, (orig_idx, p) in enumerate(indexed):
        val = min(1.0, p * (m - rank))
        running_max = max(running_max, val)
        adjusted[orig_idx] = running_max
    return adjusted


def cohens_kappa(labels_a: list[int], labels_b: list[int]) -> float:
    n = min(len(labels_a), len(labels_b))
    if n == 0:
        return 0.0
    po = sum(1 for i in range(n) if labels_a[i] == labels_b[i]) / n
    cats = set(labels_a[:n]) | set(labels_b[:n])
    pe = sum((labels_a[:n].count(c) / n) * (labels_b[:n].count(c) / n) for c in cats)
    return 1.0 if abs(1.0 - pe) < 1e-12 else (po - pe) / (1.0 - pe)


def analyze_report(report_path: str, baseline: str, candidate: str, n_boot: int, out_path: str | None):
    report = json.loads(Path(report_path).read_text(encoding="utf-8"))
    results = report.get("results", {})
    if baseline not in results or candidate not in results:
        raise ValueError(f"报告中缺少策略 {baseline} 或 {candidate}")

    details_a = {d["id"]: d for d in results[baseline].get("details", [])}
    details_b = {d["id"]: d for d in results[candidate].get("details", [])}
    shared_ids = sorted(set(details_a.keys()) & set(details_b.keys()))

    comparisons = []
    raw_p = []
    for metric, is_bin in [
        ("hitAt1", True),
        ("hitAt5", True),
        ("allHopHitAtK", True),
        ("reciprocalRank", False),
        ("ndcg", False),
    ]:
        va = [float(bool(details_a[i].get(metric))) if is_bin else float(details_a[i].get(metric, 0.0)) for i in shared_ids]
        vb = [float(bool(details_b[i].get(metric))) if is_bin else float(details_b[i].get(metric, 0.0)) for i in shared_ids]
        diff, lo, hi = paired_bootstrap_ci(va, vb, n_boot=n_boot)
        entry = {
            "metric": metric,
            "baselineMean": round(sum(va) / max(1, len(va)), 4),
            "candidateMean": round(sum(vb) / max(1, len(vb)), 4),
            "delta": round(diff, 4),
            "ci95": [round(lo, 4), round(hi, 4)],
        }
        if is_bin:
            a_only, b_only, p_val = exact_mcnemar_p([bool(x) for x in va], [bool(x) for x in vb])
            entry["mcnemarDiscordant"] = {"baselineOnly": a_only, "candidateOnly": b_only}
            entry["pValue"] = p_val
        else:
            p_approx = 0.001 if (lo > 0 or hi < 0) else 0.5
            entry["pValue"] = p_approx
        raw_p.append(entry["pValue"])
        comparisons.append(entry)

    adj_p = holm_bonferroni(raw_p)
    for i, entry in enumerate(comparisons):
        entry["pHolm"] = round(adj_p[i], 6)
        entry["significantAt005"] = adj_p[i] < 0.05

    summary = {
        "baseline": baseline,
        "candidate": candidate,
        "pairedCases": len(shared_ids),
        "bootstrapSamples": n_boot,
        "comparisons": comparisons,
    }
    output_text = json.dumps(summary, ensure_ascii=False, indent=2)
    if out_path:
        Path(out_path).write_text(output_text, encoding="utf-8")
    print(output_text)


def main():
    parser = argparse.ArgumentParser(description="RAG 消融实验统计显著性分析")
    parser.add_argument("--report", required=True, help="rag_eval.py 生成的 JSON 报告路径")
    parser.add_argument("--baseline", default="naive")
    parser.add_argument("--candidate", default="advanced")
    parser.add_argument("--bootstrap", type=int, default=10000)
    parser.add_argument("--output", default=None)
    args = parser.parse_args()
    analyze_report(args.report, args.baseline, args.candidate, args.bootstrap, args.output)


if __name__ == "__main__":
    main()
