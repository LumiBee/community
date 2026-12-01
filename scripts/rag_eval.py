#!/usr/bin/env python3
"""
LumiBee Hive RAG 知识库流式问答评测脚本（支持 Naive vs. Advanced 消融实验数据采集）

用法示例：
  # 评测 Advanced RAG（默认：Query Rewriting + 混合检索 RRF）
  python3 scripts/rag_eval.py --token "<JWT>" --mode advanced --output rag_eval_advanced.csv

  # 评测 Naive RAG（基线对比）
  python3 scripts/rag_eval.py --token "<JWT>" --mode naive --output rag_eval_naive.csv
"""

import argparse
import csv
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path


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
                    if ttft is None:
                        ttft = time.perf_counter() - start
                    chunks.append(payload)

    total_time = time.perf_counter() - start
    return (
        "".join(chunks),
        (ttft if ttft is not None else total_time),
        total_time,
        len(citations),
        rewritten_query,
    )


def evaluate(base_url: str, token: str, dataset_path: Path, output_csv: Path, mode: str):
    items = json.loads(dataset_path.read_text(encoding="utf-8"))
    rows = []

    for idx, item in enumerate(items, start=1):
        question = item["question"]
        expected_keywords = item.get("expected_keywords", [])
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
        print(f"\n=== 评测汇总 ({mode}) ===")
        print(f"成功数: {len(ok_rows)}/{len(rows)}")
        print(f"平均命中引用数: {avg_hits:.2f}")
        print(f"平均首字延迟 (TTFT): {avg_ttft:.3f}s")
        print(f"平均总耗时: {avg_total:.3f}s")
        print(f"平均关键词命中率: {avg_recall * 100:.1f}%")
        print(f"详细报告已导出至: {output_csv}")


def main():
    parser = argparse.ArgumentParser(description="Evaluate LumiBee Hive RAG endpoint (Naive vs. Advanced)")
    parser.add_argument("--base-url", default="http://localhost:8090/api")
    parser.add_argument("--token", required=True, help="JWT Bearer token")
    parser.add_argument("--mode", choices=["advanced", "naive"], default="advanced")
    parser.add_argument("--dataset", default="scripts/rag_eval_sample.json")
    parser.add_argument("--output", default="rag_eval_report.csv")
    args = parser.parse_args()
    evaluate(args.base_url, args.token, Path(args.dataset), Path(args.output), args.mode)


if __name__ == "__main__":
    main()
