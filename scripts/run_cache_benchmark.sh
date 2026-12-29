#!/usr/bin/env bash
set -euo pipefail

# 二级缓存稳态压测脚本：优先拉取真实已发布文章 slug 生成 Zipfian CSV，支持 THREADS_LIST 与 Toxiproxy RTT_LIST。
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HIVE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${HIVE_DIR}/eval-results/cache_run_$(date +%Y%m%d_%H%M%S)"
JMX_FILE="${HIVE_DIR}/eval-results/cache-benchmark.jmx"
TARGET_HOST="${TARGET_HOST:-localhost}"
TARGET_PORT="${TARGET_PORT:-8091}"
ADMIN_TOKEN="${ADMIN_TOKEN:-}"
DURATION="${DURATION:-60}"
THREADS_LIST="${THREADS_LIST:-50 100 200}"
TOXIPROXY_URL="${TOXIPROXY_URL:-}"
TOXIPROXY_NAME="${TOXIPROXY_NAME:-redis_proxy}"
if [[ -n "${RTT_LIST:-}" ]]; then
  ACTIVE_RTTS="${RTT_LIST}"
elif [[ -n "${TOXIPROXY_URL}" ]]; then
  ACTIVE_RTTS="0 2 5"
else
  ACTIVE_RTTS="0"
fi

mkdir -p "${OUT_DIR}"
ZIPF_CSV="${OUT_DIR}/zipf_slugs.csv"

python3 - "${ZIPF_CSV}" "${TARGET_HOST}" "${TARGET_PORT}" <<'PY'
import csv, json, random, sys, urllib.request
out, host, port = sys.argv[1], sys.argv[2], sys.argv[3]
slugs = []
try:
    url = f"http://{host}:{port}/api/home?page=1&size=100"
    with urllib.request.urlopen(url, timeout=5) as resp:
        data = json.loads(resp.read().decode("utf-8"))
        records = data.get("records") or data.get("articles") or (data.get("data") or {}).get("records") or []
        slugs = [r["slug"] for r in records if isinstance(r, dict) and r.get("slug")]
except Exception:
    slugs = []
if not slugs:
    slugs = [f"iot-bench-article-{i:03d}" for i in range(1, 201)]
weights = [1.0 / ((i + 1) ** 1.05) for i in range(len(slugs))]
rng = random.Random(2026)
samples = rng.choices(slugs, weights=weights, k=5000)
with open(out, "w", newline="", encoding="utf-8") as f:
    w = csv.writer(f)
    w.writerow(["slug"])
    for s in samples:
        w.writerow([s])
print(f"Generated {len(samples)} Zipfian samples from {len(slugs)} unique slugs -> {out}")
PY

for RTT in ${ACTIVE_RTTS}; do
  if [[ -n "${TOXIPROXY_URL}" ]]; then
    curl -fsS -X DELETE "${TOXIPROXY_URL}/proxies/${TOXIPROXY_NAME}/toxics/latency_down" >/dev/null 2>&1 || true
    if [[ "${RTT}" -gt 0 ]]; then
      curl -fsS -X POST "${TOXIPROXY_URL}/proxies/${TOXIPROXY_NAME}/toxics" \
        -H "Content-Type: application/json" \
        -d "{\"name\":\"latency_down\",\"type\":\"latency\",\"stream\":\"downstream\",\"attributes\":{\"latency\":${RTT},\"jitter\":0}}" >/dev/null
    fi
  fi

  for THREADS in ${THREADS_LIST}; do
    if [[ -n "${ADMIN_TOKEN}" ]]; then
      curl -fsS -X POST "http://${TARGET_HOST}:${TARGET_PORT}/api/monitoring/cache/stats/reset" \
        -H "Authorization: Bearer ${ADMIN_TOKEN}" >/dev/null || true
    fi
    JTL="${OUT_DIR}/rtt${RTT}ms_c${THREADS}.jtl"
    echo "[bench] rtt=${RTT}ms threads=${THREADS} duration=${DURATION}s -> ${JTL}"
    if command -v jmeter >/dev/null 2>&1; then
      jmeter -n -t "${JMX_FILE}" \
        -Jhost="${TARGET_HOST}" -Jport="${TARGET_PORT}" \
        -Jthreads="${THREADS}" -Jduration="${DURATION}" \
        -Jcsv="${ZIPF_CSV}" -l "${JTL}"
    else
      echo "[bench] jmeter not installed; skipping execution"
      exit 0
    fi
    if [[ -n "${ADMIN_TOKEN}" ]]; then
      curl -fsS "http://${TARGET_HOST}:${TARGET_PORT}/api/monitoring/cache/invalidation-metrics" \
        -H "Authorization: Bearer ${ADMIN_TOKEN}" > "${OUT_DIR}/invalidation_rtt${RTT}ms_c${THREADS}.json" || true
    fi
  done
done

echo "[bench] completed -> ${OUT_DIR}"
