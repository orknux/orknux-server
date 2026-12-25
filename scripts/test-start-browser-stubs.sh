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

# 4. Pre-existing GreenMail container isolation: mock docker in PATH and verify
# that (a) startup failure before docker run never removes any pre-existing
# container, and (b) normal start + stop removes ONLY the container ID created
# by this run, leaving pre-existing containers untouched.
MOCK_BIN="$TMP/mock-bin"
mkdir -p "$MOCK_BIN"
DOCKER_LOG="$TMP/docker.log"
: > "$DOCKER_LOG"
cat > "$MOCK_BIN/docker" <<EOF
#!/usr/bin/env bash
echo "\$*" >> "$DOCKER_LOG"
if [ "\$1" = "run" ]; then
  echo "created-cid-12345"
fi
EOF
chmod +x "$MOCK_BIN/docker"

# 4a. Failure before container creation must not call docker rm at all.
STATE_DOCKER_FAIL="$TMP/state-docker-fail"
if PATH="$MOCK_BIN:$PATH" SUITE_DIR="$PARTIAL_DIR" ORKNUX_STUB_HOST="127.0.0.2" SKIP_GREENMAIL=0 ENV_OUT="$TMP/dfail.env" STATE_DIR="$STATE_DOCKER_FAIL" bash "$SCRIPT" start >"$TMP/dfail.log" 2>&1; then
  check 0 "docker failure test unexpectedly succeeded"
else
  rm_calls="$(grep -c '^rm ' "$DOCKER_LOG" || true)"
  check "$([ "$rm_calls" -eq 0 ] && echo 1 || echo 0)" "startup failure before GreenMail creation does not remove pre-existing containers (rm calls=$rm_calls)"
fi

# 4b. Normal start + stop removes ONLY the created container ID (created-cid-12345).
: > "$DOCKER_LOG"
# Stand up a temporary TCP listener on port 18343 so wait_tcp for GreenMail succeeds.
python3 -c '
import socket, time
s = socket.socket()
s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.bind(("0.0.0.0", 18343))
s.listen(5)
time.sleep(15)
' &
FAKE_IMAP_PID=$!
sleep 0.3
STATE_DOCKER_OK="$TMP/state-docker-ok"
if PATH="$MOCK_BIN:$PATH" SUITE_DIR="$SUITE_DIR" ORKNUX_STUB_HOST="127.0.0.2" SKIP_GREENMAIL=0 IMAP_PORT=18343 ENV_OUT="$TMP/dok.env" STATE_DIR="$STATE_DOCKER_OK" bash "$SCRIPT" start >"$TMP/dok.log" 2>&1; then
  PATH="$MOCK_BIN:$PATH" SKIP_GREENMAIL=0 STATE_DIR="$STATE_DOCKER_OK" bash "$SCRIPT" stop
  rm_created="$(grep -c '^rm -f created-cid-12345$' "$DOCKER_LOG" || true)"
  rm_total="$(grep -c '^rm ' "$DOCKER_LOG" || true)"
  check "$([ "$rm_created" -eq 1 ] && [ "$rm_total" -eq 1 ] && echo 1 || echo 0)" "normal start+stop removes only the created container ID (rm_created=$rm_created, rm_total=$rm_total)"
else
  PATH="$MOCK_BIN:$PATH" SKIP_GREENMAIL=0 STATE_DIR="$STATE_DOCKER_OK" bash "$SCRIPT" stop || true
  check 0 "normal start with mock docker failed: $(cat "$TMP/dok.log")"
fi
kill "$FAKE_IMAP_PID" 2>/dev/null || true

# 5. Active state directory guard: a second start against an already-active
# STATE_DIR must fail without modifying pids, without modifying
# imap_container_id, and without calling docker rm on the first run's container.
: > "$DOCKER_LOG"
STATE_ACTIVE="$TMP/state-active"
mkdir -p "$STATE_ACTIVE"
printf '999991\n999992\n' > "$STATE_ACTIVE/pids"
printf 'first-run-cid-999\n' > "$STATE_ACTIVE/imap_container_id"
if PATH="$MOCK_BIN:$PATH" SUITE_DIR="$PARTIAL_DIR" ORKNUX_STUB_HOST="127.0.0.2" SKIP_GREENMAIL=0 ENV_OUT="$TMP/active.env" STATE_DIR="$STATE_ACTIVE" bash "$SCRIPT" start >"$TMP/active.log" 2>&1; then
  check 0 "second start against active STATE_DIR unexpectedly succeeded"
else
  pids_kept="$(tr '\n' ',' < "$STATE_ACTIVE/pids")"
  cid_kept="$(cat "$STATE_ACTIVE/imap_container_id")"
  rm_calls="$(grep -c '^rm ' "$DOCKER_LOG" || true)"
  check "$([ "$pids_kept" = "999991,999992," ] && [ "$cid_kept" = "first-run-cid-999" ] && [ "$rm_calls" -eq 0 ] && echo 1 || echo 0)" \
    "second start against active STATE_DIR fails and preserves first run's PIDs and container ID (pids=$pids_kept cid=$cid_kept rm=$rm_calls)"
fi

echo "Summary: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
