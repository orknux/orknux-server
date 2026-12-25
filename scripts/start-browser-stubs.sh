#!/usr/bin/env bash
# Start (or stop) the scripted model stubs and GreenMail IMAP container that the
# browser suite's stubbed checks expect (issue #111).
#
# Each Python stub is given its own non-overlapping port on 0.0.0.0 so checks
# can run in parallel without port clashes, and its reach-address from inside
# the `orknux-one-suite` container (`http://${ORKNUX_STUB_HOST}:<port>`) is
# appended to `$GITHUB_ENV` (or `$ENV_OUT`).
set -euo pipefail

ACTION="${1:-start}"
STUB_HOST="${ORKNUX_STUB_HOST:-172.17.0.1}"
SUITE_DIR="${SUITE_DIR:-orknux-ui/scripts/suite}"
STATE_DIR="${STATE_DIR:-/tmp/orknux-browser-stubs}"
ENV_OUT="${ENV_OUT:-${GITHUB_ENV:-/dev/null}}"
SKIP_GREENMAIL="${SKIP_GREENMAIL:-0}"
IMAP_PORT="${IMAP_PORT:-3143}"
IMAP_CONTAINER="${IMAP_CONTAINER:-imap-stub-$$-$(date +%s)}"
STUB_TIMEOUT_S="${STUB_TIMEOUT_S:-15}"

# (env_var script_name port)
# Note: image-stub.py currently binds 127.0.0.1 in the pinned orknux-ui
# submodule and will be added here alongside its 0.0.0.0 fix + submodule bump.
STUBS=(
  "ORKNUX_FLAG_STUB flag-stub.py 18201"
  "ORKNUX_SLOW_CHAT_STUB slow-chat-stub.py 18202"
  "ORKNUX_STOP_MIDTURN_STUB stop-midturn-stub.py 18203"
  "ORKNUX_ACK_STUB ack-stub.py 18204"
  "ORKNUX_GROUP_STUB group-stub.py 18205"
  "ORKNUX_DECISION_STUB decision-stub.py 18207"
  "ORKNUX_GOAL_STUB goal-stub.py 18208"
  "ORKNUX_PROGRESS_STUB task-progress-stub.py 18209"
  "ORKNUX_REASONING_STUB reasoning-stub.py 18210"
  "ORKNUX_MESSAGE_STUB message-stub.py 18211"
  "ORKNUX_FEEDS_STUB feeds-stub.py 18212"
)

wait_tcp() {
  local host="$1"
  local port="$2"
  local timeout_s="$3"
  python3 - "$host" "$port" "$timeout_s" <<'PY'
import socket, sys, time
host = sys.argv[1]
port = int(sys.argv[2])
deadline = time.monotonic() + float(sys.argv[3])
while time.monotonic() < deadline:
    try:
        with socket.create_connection((host, port), timeout=0.5):
            sys.exit(0)
    except OSError:
        time.sleep(0.2)
sys.exit(1)
PY
}

stop_all() {
  if [ -f "$STATE_DIR/pids" ]; then
    while read -r pid; do
      [ -n "$pid" ] && kill "$pid" 2>/dev/null || true
    done < "$STATE_DIR/pids"
    rm -f "$STATE_DIR/pids"
  fi
  if [ -f "$STATE_DIR/imap_container_id" ] && command -v docker >/dev/null 2>&1; then
    local cid
    cid="$(cat "$STATE_DIR/imap_container_id")"
    [ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true
    rm -f "$STATE_DIR/imap_container_id"
  fi
}

if [ "$ACTION" = "stop" ]; then
  stop_all
  exit 0
fi

if [ "$ACTION" != "start" ]; then
  echo "Usage: $0 [start|stop]" >&2
  exit 2
fi

if [ -s "$STATE_DIR/pids" ] || [ -s "$STATE_DIR/imap_container_id" ]; then
  echo "::error::State directory ${STATE_DIR} already has active stub state; stop it first or use a distinct STATE_DIR" >&2
  exit 1
fi

mkdir -p "$STATE_DIR"
: > "$STATE_DIR/pids"

started=0
for entry in "${STUBS[@]}"; do
  read -r env_var script port <<< "$entry"
  script_path="${SUITE_DIR}/${script}"
  if [ ! -f "$script_path" ]; then
    echo "::error::Missing required stub: ${script_path}" >&2
    stop_all
    exit 1
  fi
  log_file="${STATE_DIR}/${script}.log"
  python3 "$script_path" "$port" >"$log_file" 2>&1 &
  pid=$!
  echo "$pid" >> "$STATE_DIR/pids"
  if ! wait_tcp "$STUB_HOST" "$port" "$STUB_TIMEOUT_S"; then
    echo "::error::Stub ${script} not reachable at ${STUB_HOST}:${port}" >&2
    cat "$log_file" >&2 || true
    stop_all
    exit 1
  fi
  if ! kill -0 "$pid" 2>/dev/null; then
    echo "::error::Stub ${script} exited unexpectedly" >&2
    cat "$log_file" >&2 || true
    stop_all
    exit 1
  fi
  echo "${env_var}=http://${STUB_HOST}:${port}" >> "$ENV_OUT"
  echo "started ${script} on :${port} (${env_var}=http://${STUB_HOST}:${port})"
  started=$((started + 1))
done

if [ "$SKIP_GREENMAIL" != "1" ]; then
  cid="$(docker run -d --name "$IMAP_CONTAINER" \
    -p "${IMAP_PORT}:3143" \
    -e GREENMAIL_OPTS='-Dgreenmail.setup.test.imap -Dgreenmail.hostname=0.0.0.0 -Dgreenmail.users=reader:app-password -Dgreenmail.verbose' \
    greenmail/standalone:2.1.8)"
  echo "$cid" > "$STATE_DIR/imap_container_id"
  if ! wait_tcp "$STUB_HOST" "$IMAP_PORT" 60; then
    echo "::error::GreenMail not reachable at ${STUB_HOST}:${IMAP_PORT}" >&2
    docker logs "$cid" 2>&1 | tail -40 >&2 || true
    stop_all
    exit 1
  fi
  echo "ORKNUX_IMAP_STUB=${STUB_HOST}:${IMAP_PORT}" >> "$ENV_OUT"
  echo "started greenmail/standalone:2.1.8 (${cid}) on :${IMAP_PORT} (ORKNUX_IMAP_STUB=${STUB_HOST}:${IMAP_PORT})"
fi

echo "ready: ${started} python stubs"
