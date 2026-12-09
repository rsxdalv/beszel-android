#!/usr/bin/env bash
# Run the real Beszel hub for testing.
#   tools/hub.sh start|stop|restart|status|reset|logs
# Env (see tools/lib.sh): BESZEL_TOOLS_DIR HUB_HOST HUB_PORT HUB_DATA HUB_EMAIL HUB_PASSWORD
# Extra hub env vars (e.g. SHARE_ALL_SYSTEMS, BESZEL_HUB_*) are inherited from the caller.
set -uo pipefail
. "$(dirname "$0")/lib.sh"
BIN="$BESZEL_TOOLS_DIR/bin/beszel-hub"
RUN_DIR="$BESZEL_TOOLS_DIR/data"
PIDFILE="$RUN_DIR/hub.pid"
LOGFILE="$RUN_DIR/hub.log"
mkdir -p "$RUN_DIR"

is_running() { [ -f "$PIDFILE" ] && kill -0 "$(cat "$PIDFILE")" 2>/dev/null; }
healthy() { curl -fsS --max-time 2 "$HUB_URL/api/health" >/dev/null 2>&1; }

bootstrap_user() {
  # first-run endpoint exists only while the DB has zero users
  local fr
  fr=$(curl -fsS --max-time 5 "$HUB_URL/api/beszel/first-run" 2>/dev/null || echo '{}')
  if echo "$fr" | grep -q '"firstRun":true'; then
    local code
    code=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 10 -X POST -H 'Content-Type: application/json' \
      -d "{\"email\":\"$HUB_EMAIL\",\"password\":\"$HUB_PASSWORD\"}" "$HUB_URL/api/beszel/create-user")
    echo "bootstrap user $HUB_EMAIL: HTTP $code"
  fi
}

cmd_start() {
  [ -x "$BIN" ] || { echo "missing $BIN - run tools/build-reference.sh" >&2; exit 1; }
  if is_running && healthy; then echo "hub already running (pid $(cat "$PIDFILE")) at $HUB_URL"; return 0; fi
  mkdir -p "$HUB_DATA"
  # shellcheck disable=SC2086
  nohup "$BIN" serve --http "$HUB_HOST:$HUB_PORT" --dir "$HUB_DATA" >>"$LOGFILE" 2>&1 &
  echo $! >"$PIDFILE"
  for _ in $(seq 1 60); do healthy && break; sleep 0.5; done
  healthy || { echo "hub failed to become healthy; see $LOGFILE" >&2; tail -20 "$LOGFILE" >&2; exit 1; }
  bootstrap_user
  echo "hub up: $HUB_URL (pid $(cat "$PIDFILE"), data $HUB_DATA, log $LOGFILE)"
}

cmd_stop() {
  if is_running; then
    local pid; pid=$(cat "$PIDFILE")
    kill "$pid" 2>/dev/null
    for _ in $(seq 1 40); do kill -0 "$pid" 2>/dev/null || break; sleep 0.25; done
    kill -9 "$pid" 2>/dev/null || true
    echo "hub stopped"
  else
    echo "hub not running"
  fi
  rm -f "$PIDFILE"
}

cmd_status() {
  if is_running && healthy; then echo "running pid=$(cat "$PIDFILE") url=$HUB_URL"; exit 0; fi
  if is_running; then echo "process alive but not healthy (pid $(cat "$PIDFILE"))"; exit 2; fi
  echo "stopped"; exit 1
}

cmd_reset() {
  cmd_stop
  rm -rf "$HUB_DATA"
  : >"$LOGFILE"
  echo "hub data wiped ($HUB_DATA)"
  cmd_start
}

case "${1:-}" in
  start) cmd_start ;;
  stop) cmd_stop ;;
  restart) cmd_stop; cmd_start ;;
  status) cmd_status ;;
  reset) cmd_reset ;;
  logs) tail -n "${2:-50}" "$LOGFILE" ;;
  *) echo "usage: $0 start|stop|restart|status|reset|logs" >&2; exit 64 ;;
esac
