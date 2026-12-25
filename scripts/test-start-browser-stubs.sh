#!/usr/bin/env bash
# Regression checks for scripts/start-browser-stubs.sh (issue #111).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SCRIPT="$ROOT/scripts/start-browser-stubs.sh"
SUITE_DIR="${SUITE_DIR:-$ROOT/orknux-ui/scripts/suite}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

pass=0
fail=0
check() {
  local ok="$1"
  local msg="$2"
  if [ "$ok" = "1" ]; then
    echo "PASS: $msg"
    pass=$((pass + 1))
  else
    echo "FAIL: $msg" >&2
    fail=$((fail + 1))
  fi
}

# 1. Happy path: all 11 stubs bind 0.0.0.0 and are reachable via a non-127.0.0.1
# advertised host (127.0.0.2 on Linux rejects 127.0.0.1-only listeners while
# accepting 0.0.0.0 listeners).
ENV_OUT="$TMP/happy.env"
STATE_HAPPY="$TMP/state-happy"
if SUITE_DIR="$SUITE_DIR" ORKNUX_STUB_HOST="127.0.0.2" SKIP_GREENMAIL=1 ENV_OUT="$ENV_OUT" STATE_DIR="$STATE_HAPPY" bash "$SCRIPT" start >"$TMP/happy.log" 2>&1; then
  count="$(wc -l < "$ENV_OUT")"
  check "$([ "$count" -eq 11 ] && echo 1 || echo 0)" "happy path started all 11 stubs reachable on 127.0.0.2 (env lines=$count)"
else
  check 0 "happy path failed: $(cat "$TMP/happy.log")"
fi
SKIP_GREENMAIL=1 STATE_DIR="$STATE_HAPPY" bash "$SCRIPT" stop
check "$([ ! -f "$STATE_HAPPY/pids" ] && echo 1 || echo 0)" "stop cleaned up pids file"

# 2. Missing required stub: copy only the first two stubs into a temp dir so
# startup starts them and then hits a missing required stub; must fail non-zero
# AND stop the already-started processes.
PARTIAL_DIR="$TMP/partial-suite"
mkdir -p "$PARTIAL_DIR"
cp "$SUITE_DIR/flag-stub.py" "$SUITE_DIR/slow-chat-stub.py" "$PARTIAL_DIR/"
STATE_MISS="$TMP/state-miss"
if SUITE_DIR="$PARTIAL_DIR" ORKNUX_STUB_HOST="127.0.0.2" SKIP_GREENMAIL=1 ENV_OUT="$TMP/miss.env" STATE_DIR="$STATE_MISS" bash "$SCRIPT" start >"$TMP/miss.log" 2>&1; then
  check 0 "missing stub unexpectedly succeeded"
else
  has_err="$(grep -c 'Missing required stub' "$TMP/miss.log" || true)"
  check "$([ "$has_err" -ge 1 ] && echo 1 || echo 0)" "missing required stub fails startup with error"
  # Verify port 18201 (flag-stub.py) was cleaned up and is no longer listening.
  still_up="$(python3 -c 'import socket; s=socket.socket(); print(1 if s.connect_ex(("127.0.0.1", 18201))==0 else 0)')"
  check "$([ "$still_up" -eq 0 ] && echo 1 || echo 0)" "missing stub cleaned up previously started helpers (port 18201 closed)"
fi

# 3. Loopback-only stub: replace flag-stub.py with a 127.0.0.1-only server and
# probe via 127.0.0.2; must fail readiness (catching container-unreachable stubs).
LOOP_DIR="$TMP/loop-suite"
mkdir -p "$LOOP_DIR"
cat > "$LOOP_DIR/flag-stub.py" <<'PY'
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer
class H(BaseHTTPRequestHandler):
    def log_message(self, *_): pass
HTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
PY
STATE_LOOP="$TMP/state-loop"
if SUITE_DIR="$LOOP_DIR" ORKNUX_STUB_HOST="127.0.0.2" SKIP_GREENMAIL=1 ENV_OUT="$TMP/loop.env" STATE_DIR="$STATE_LOOP" STUB_TIMEOUT_S=2 bash "$SCRIPT" start >"$TMP/loop.log" 2>&1; then
  SKIP_GREENMAIL=1 STATE_DIR="$STATE_LOOP" bash "$SCRIPT" stop
  check 0 "loopback-only stub unexpectedly passed readiness on 127.0.0.2"
else
  has_unreach="$(grep -c 'not reachable at 127.0.0.2:18201' "$TMP/loop.log" || true)"
  check "$([ "$has_unreach" -ge 1 ] && echo 1 || echo 0)" "loopback-only stub fails advertised-address readiness probe"
fi

echo "Summary: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
