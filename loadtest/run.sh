#!/usr/bin/env bash
# Builds the sample service and load-tests it in three configurations, writing a Markdown table to
# build/load-test/results.md. Uses a local k6 if there is one, otherwise the grafana/k6 Docker image (Linux).
#
#   ./loadtest/run.sh
#   DURATION_S=15 WARMUP_S=5 ./loadtest/run.sh    # quick smoke run
set -euo pipefail
cd "$(dirname "$0")/.."

K6_IMAGE=grafana/k6:1.0.0
PORT=${PORT:-8080}
export DURATION_S=${DURATION_S:-45}
export WARMUP_S=${WARMUP_S:-15}
OUT="$PWD/build/load-test"
rm -rf "$OUT"
mkdir -p "$OUT"

./gradlew :payments-sample-service:installDist --quiet
SERVICE="$PWD/payments-sample-service/build/install/payments-sample-service/bin/payments-sample-service"

SERVICE_PID=""
stop_service() {
  if [[ -n "$SERVICE_PID" ]]; then
    kill "$SERVICE_PID" 2>/dev/null || true
    wait "$SERVICE_PID" 2>/dev/null || true
    SERVICE_PID=""
  fi
}
trap stop_service EXIT

run_k6() {
  if command -v k6 >/dev/null; then
    ROW_FILE="$OUT/row.md" k6 run --quiet loadtest/charges.js
  else
    docker run --rm --network host --user "$(id -u):$(id -g)" \
      -v "$PWD/loadtest:/scripts:ro" -v "$OUT:/out" \
      -e BASE_URL -e RATE -e DURATION_S -e WARMUP_S -e STRICT -e LABEL -e ROW_FILE=/out/row.md \
      "$K6_IMAGE" run --quiet /scripts/charges.js
  fi
}

# scenario <label> <charge threads> <new charges per second> <strict thresholds?>
scenario() {
  if curl -fs "http://127.0.0.1:$PORT/health" >/dev/null 2>&1; then
    echo "Port $PORT is already serving; set PORT to a free one" >&2
    exit 1
  fi
  # A fresh process per scenario: no keys or breaker state carried over.
  JAVA_OPTS="-Xms1g -Xmx1g" PORT="$PORT" CHARGE_THREADS="$2" "$SERVICE" &
  SERVICE_PID=$!
  for _ in $(seq 1 100); do
    curl -fs "http://127.0.0.1:$PORT/health" >/dev/null 2>&1 && break
    sleep 0.2
  done
  curl -fs "http://127.0.0.1:$PORT/health" >/dev/null

  rm -f "$OUT/row.md"
  LABEL="$1" RATE="$3" STRICT="$4" BASE_URL="http://127.0.0.1:$PORT" run_k6 || FAILED+=("$1")
  [[ -f "$OUT/row.md" ]] && cat "$OUT/row.md" >>"$OUT/results.md"
  stop_service
}

{
  echo "| Scenario | Offered | Requests/s | p50 | p95 | p99 | max | replay p99 | 503 | unexpected | dropped |"
  echo "|---|---|---|---|---|---|---|---|---|---|---|"
} >"$OUT/results.md"
FAILED=()

scenario "256 threads" 256 1000 true
scenario "64 threads" 64 1000 false
scenario "256 threads, double load" 256 2000 false

echo
cat "$OUT/results.md"
if ((${#FAILED[@]})); then
  echo "k6 thresholds or checks failed in: ${FAILED[*]}" >&2
  exit 1
fi
