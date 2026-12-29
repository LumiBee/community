#!/usr/bin/env python3
"""
LumiBee Hive RAG 知识库评测脚本：
1. async（默认）：调用后端 /ai/rag/evaluate/async 执行全策略消融评测（bm25 / naive / hybrid / rerank / advanced_no_graph / advanced），导出 CSV / Markdown / JSON
2. stream：逐题请求 /ai/rag/chat/stream 采集首字延迟（TTFT）与端到端生成耗时

用法示例：
  # 异步消融评测（推荐，含图表数据与 Markdown 汇总）
  python3 scripts/rag_eval.py --token "<JWT>" --task async --include-gen --output-prefix rag_ablation

  # 流式端到端 TTFT 评测
  python3 scripts/rag_eval.py --token "<JWT>" --task stream --mode advanced --output rag_stream.csv
"""

import argparse
import csv
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

DEFAULT_MODES = ["bm25", "naive", "hybrid", "rerank", "advanced_no_graph", "advanced"]


def http_json(url: str, token: str, method: str = "GET", payload: dict | None = None, timeout: int = 60) -> dict:
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/json",
    }
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def run_async_eval(
    base_url: str,
    token: str,
    modes: list[str],
    top_k: int,
    include_gen: bool,
    gen_limit: int,
    dataset_path: str | None,
    output_prefix: str,
):
    payload: dict = {
        "modes": modes,
        "topK": top_k,
        "includeGenerationEval": include_gen,
        "generationSampleLimit": gen_limit,
    }
    if dataset_path:
        payload["cases"] = json.loads(Path(dataset_path).read_text(encoding="utf-8"))

    base = base_url.rstrip("/")
    job = http_json(f"{base}/ai/rag/evaluate/async", token, method="POST", payload=payload)
    job_id = job["jobId"]
    print(f"已创建异步评测任务: {job_id} (modes={modes})")

    report = None
    while True:
        status = http_json(f"{base}/ai/rag/evaluate/jobs/{job_id}", token, method="GET")
        state = status.get("status")
        print(
            f"  进度: {status.get('completedModes', 0)}/{status.get('totalModes', len(modes))} "
            f"| 当前模式={status.get('currentMode', '-')}"
        )
        if state == "COMPLETED":
            report = status.get("report", {})
            break
        if state == "FAILED":
            raise RuntimeError(f"异步评测失败: {status.get('error')}")
        time.sleep(1.5)

    ts_dir = Path(output_prefix).parent / f"run_{time.strftime('%Y%m%d_%H%M%S')}"
    if output_prefix == "rag_ablation":
        ts_dir.mkdir(parents=True, exist_ok=True)
        out_prefix_path = ts_dir / "rag_ablation"
    else:
        out_prefix_path = Path(output_prefix)
        out_prefix_path.parent.mkdir(parents=True, exist_ok=True)

    out_json = Path(f"{out_prefix_path}.json")
    out_csv = Path(f"{out_prefix_path}.csv")
    out_md = Path(f"{out_prefix_path}.md")
    out_meta = out_prefix_path.parent / "run_metadata.json"
    out_json.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    out_meta.write_text(
        json.dumps(
            {
                "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
                "baseUrl": base,
                "jobId": job_id,
                "modes": modes,
                "topK": top_k,
                "includeGenerationEval": include_gen,
                "generationSampleLimit": gen_limit,
                "datasetPath": dataset_path or "classpath:rag/eval-dataset.json",
                "judgeModel": report.get("judgeModel", "default"),
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )

    results = report.get("results", {})
    csv_fields = [
        "mode", "hitRateAt1", "hitRateAt3", "hitRateAt5", "recallAt5", "allHopRecallAt5",
        "mrrAt5", "fullHopMrrAt5", "ndcgAt5", "avgContextPrecision", "avgKeywordCoverage",
        "falseRefusalRate", "outOfDomainRejectionRate", "avgLatencyMs", "p95LatencyMs",
        "avgClaimFaithfulness", "avgFaithfulness", "avgAnswerRelevance",
        "avgCitationPrecision", "avgCitationRecall", "avgCitationF1", "avgKeyPointRecall",
    ]
    rows = []
    md_lines = [
        "| 策略 | Hit@1 | Hit@5 | Recall@5 | All-Hop@5 | MRR@5 | Full-Hop MRR | NDCG@5 | 误拒率 | 库外拒答率 | 平均(ms) | P95(ms) | 声明忠实度 | 引用F1 | 要点召回 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for mode in report.get("modes", modes):
        m = results.get(mode, {})
        gen = m.get("generationMetrics") or {}
        rows.append({
            "mode": mode,
            "hitRateAt1": m.get("hitRateAt1", 0),
            "hitRateAt3": m.get("hitRateAt3", 0),
            "hitRateAt5": m.get("hitRateAt5", 0),
            "recallAt5": m.get("recallAt5", 0),
            "allHopRecallAt5": m.get("allHopRecallAt5", 0),
            "mrrAt5": m.get("mrrAt5", 0),
            "fullHopMrrAt5": m.get("fullHopMrrAt5", 0),
            "ndcgAt5": m.get("ndcgAt5", 0),
            "avgContextPrecision": m.get("avgContextPrecision", 0),
            "avgKeywordCoverage": m.get("avgKeywordCoverage", 0),
            "falseRefusalRate": m.get("falseRefusalRate", 0),
            "outOfDomainRejectionRate": m.get("outOfDomainRejectionRate", 0),
            "avgLatencyMs": m.get("avgLatencyMs", 0),
            "p95LatencyMs": m.get("p95LatencyMs", 0),
            "avgClaimFaithfulness": gen.get("avgClaimFaithfulness", ""),
            "avgFaithfulness": gen.get("avgFaithfulness", ""),
            "avgAnswerRelevance": gen.get("avgAnswerRelevance", ""),
            "avgCitationPrecision": gen.get("avgCitationPrecision", ""),
            "avgCitationRecall": gen.get("avgCitationRecall", ""),
            "avgCitationF1": gen.get("avgCitationF1", ""),
            "avgKeyPointRecall": gen.get("avgKeyPointRecall", ""),
        })
        claim_str = (
            f"{gen['avgClaimFaithfulness'] * 100:.1f}% ({gen.get('avgFaithfulness', 0):.2f}/5)"
            if "avgClaimFaithfulness" in gen else "-"
        )
        cite_f1_str = f"{gen['avgCitationF1'] * 100:.1f}%" if "avgCitationF1" in gen else "-"
        kp_str = f"{gen['avgKeyPointRecall'] * 100:.1f}%" if "avgKeyPointRecall" in gen else "-"
        md_lines.append(
            f"| {mode} | {m.get('hitRateAt1', 0) * 100:.1f}% | {m.get('hitRateAt5', 0) * 100:.1f}% | "
            f"{m.get('recallAt5', 0) * 100:.1f}% | {m.get('allHopRecallAt5', 0) * 100:.1f}% | "
            f"{m.get('mrrAt5', 0):.4f} | {m.get('fullHopMrrAt5', 0):.4f} | {m.get('ndcgAt5', 0):.4f} | "
            f"{m.get('falseRefusalRate', 0) * 100:.1f}% | {m.get('outOfDomainRejectionRate', 0) * 100:.1f}% | "
            f"{m.get('avgLatencyMs', 0):.1f} | {m.get('p95LatencyMs', 0)} | {claim_str} | {cite_f1_str} | {kp_str} |"
        )

    with out_csv.open("w", newline="", encoding="utf-8-sig") as f:
        writer = csv.DictWriter(f, fieldnames=csv_fields)
        writer.writeheader()
        writer.writerows(rows)

    out_md.write_text("\n".join(md_lines) + "\n", encoding="utf-8")
    print("\n" + "\n".join(md_lines))
    print(f"\n评测报告已保存:\n  JSON: {out_json}\n  CSV:  {out_csv}\n  MD:   {out_md}")


def query_sse(
    base_url: str,
    token: str,
    question: str,
    file_name: str | None = None,
    mode: str = "advanced",
    timeout: int = 120,
):
    params = {"question": question, "mode": mode}
    if file_name:
        params["fileName"] = file_name
    url = f"{base_url.rstrip('/')}/ai/rag/chat/stream?{urllib.parse.urlencode(params)}"
    req = urllib.request.Request(
        url,
        headers={
            "Accept": "text/event-stream",
            "Authorization": f"Bearer {token}",
        },
    )
    start = time.perf_counter()
    ttft = None
    chunks = []
    citations = []
    rewritten_query = question
    current_event = "message"

    with urllib.request.urlopen(req, timeout=timeout) as resp:
        for raw_line in resp:
            line = raw_line.decode("utf-8", errors="ignore").strip()
            if not line:
                current_event = "message"
                continue
            if line.startswith(":"):
                continue
            if line.startswith("event:"):
                current_event = line[6:].strip()
                continue
            if line.startswith("data:"):
                payload = line[5:].strip()
                if payload == "[DONE]":
                    break
                if current_event == "meta":
                    try:
                        meta = json.loads(payload)
                        rewritten_query = meta.get("rewrittenQuery", question)
                    except json.JSONDecodeError:
                        pass
                elif current_event == "citations":
                    try:
                        citations = json.loads(payload)
                    except json.JSONDecodeError:
                        pass
                else:
                    text = payload
                    if current_event == "delta":
                        try:
                            parsed = json.loads(payload)
                            if isinstance(parsed, dict) and "text" in parsed:
                                text = str(parsed["text"])
                        except json.JSONDecodeError:
                            pass
                    if ttft is None:
                        ttft = time.perf_counter() - start
                    chunks.append(text)

    total_time = time.perf_counter() - start
    return (
        "".join(chunks),
        (ttft if ttft is not None else total_time),
        total_time,
        len(citations),
        rewritten_query,
    )


def evaluate_stream(base_url: str, token: str, dataset_path: Path, output_csv: Path, mode: str):
    items = json.loads(dataset_path.read_text(encoding="utf-8"))
    rows = []

    for idx, item in enumerate(items, start=1):
        question = item["question"]
        expected_keywords = item.get("expectedKeywords") or item.get("expected_keywords", [])
        file_name = item.get("file_name")

        try:
            answer, ttft, total, citation_count, rewritten = query_sse(
                base_url, token, question, file_name, mode=mode
            )
            matched = [kw for kw in expected_keywords if kw.lower() in answer.lower()]
            recall = (len(matched) / len(expected_keywords)) if expected_keywords else 1.0
            status = "OK"
        except Exception as exc:
            answer, ttft, total, citation_count, rewritten, recall, status = (
                "",
                0.0,
                0.0,
                0,
                question,
                0.0,
                f"ERROR: {exc}",
            )

        rows.append(
            {
                "id": idx,
                "mode": mode,
                "question": question,
                "rewritten_query": rewritten,
                "citation_count": citation_count,
                "ttft_sec": round(ttft, 3),
                "total_sec": round(total, 3),
                "keyword_recall": round(recall, 3),
                "status": status,
                "answer_preview": answer[:120].replace("\n", " "),
            }
        )
        print(
            f"[{idx}/{len(items)}] [{mode}] {status} | Hits={citation_count} | TTFT={ttft:.2f}s | Total={total:.2f}s | Recall={recall:.2f}"
        )

    with output_csv.open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        writer.writeheader()
        writer.writerows(rows)

    ok_rows = [r for r in rows if r["status"] == "OK"]
    if ok_rows:
        avg_ttft = sum(r["ttft_sec"] for r in ok_rows) / len(ok_rows)
        avg_total = sum(r["total_sec"] for r in ok_rows) / len(ok_rows)
        avg_recall = sum(r["keyword_recall"] for r in ok_rows) / len(ok_rows)
        avg_hits = sum(r["citation_count"] for r in ok_rows) / len(ok_rows)
        print(f"\n=== 流式评测汇总 ({mode}) ===")
        print(f"成功数: {len(ok_rows)}/{len(rows)}")
        print(f"平均命中引用数: {avg_hits:.2f}")
        print(f"平均首字延迟 (TTFT): {avg_ttft:.3f}s")
        print(f"平均总耗时: {avg_total:.3f}s")
        print(f"平均关键词命中率: {avg_recall * 100:.1f}%")
        print(f"详细报告已导出至: {output_csv}")


def main():
    parser = argparse.ArgumentParser(description="Evaluate LumiBee Hive RAG system")
    parser.add_argument("--base-url", default="http://localhost:8090/api")
    parser.add_argument("--token", required=True, help="JWT Bearer token")
    parser.add_argument("--task", choices=["async", "stream"], default="async")
    parser.add_argument("--modes", nargs="+", default=DEFAULT_MODES)
    parser.add_argument("--top-k", type=int, default=5)
    parser.add_argument("--include-gen", action="store_true")
    parser.add_argument("--gen-limit", type=int, default=6)
    parser.add_argument("--mode", choices=DEFAULT_MODES, default="advanced")
    parser.add_argument("--dataset", default=None)
    parser.add_argument("--output-prefix", default="rag_ablation_report")
    parser.add_argument("--output", default="rag_eval_report.csv")
    args = parser.parse_args()

    raw_modes = []
    for item in args.modes:
        for part in item.split(","):
            cleaned = part.strip()
            if cleaned:
                raw_modes.append(cleaned)

    if args.task == "async":
        run_async_eval(
            args.base_url,
            args.token,
            raw_modes or DEFAULT_MODES,
            args.top_k,
            args.include_gen,
            args.gen_limit,
            args.dataset,
            args.output_prefix,
        )
    else:
        dataset_path = Path(args.dataset or "scripts/rag_eval_sample.json")
        evaluate_stream(args.base_url, args.token, dataset_path, Path(args.output), args.mode)


if __name__ == "__main__":
    main()
