#!/usr/bin/env bash
# Smoke test: real Go agent <-> real hub, in WebSocket mode (universal token), WebSocket mode
# (per-system token) and SSH mode (hub dials the agent). Hub must be running (tools/hub.sh start).
set -uo pipefail
. "$(dirname "$0")/lib.sh"
HUBCTL="$TOOLS_SH_DIR/hubctl"
AGENT="$BESZEL_TOOLS_DIR/bin/beszel-agent"
WORK="$BESZEL_TOOLS_DIR/data/smoke"
SSH_PORT="${SMOKE_SSH_PORT:-45877}"
rm -rf "$WORK"; mkdir -p "$WORK"
PIDS=()
cleanup() { for p in "${PIDS[@]:-}"; do [ -n "$p" ] && kill "$p" 2>/dev/null; done; }
trap cleanup EXIT

wait_up() { # name timeout
  local name="$1" t="${2:-40}"
  for _ in $(seq 1 $((t*2))); do
    "$HUBCTL" systems 2>/dev/null | grep -E "^$name +up " >/dev/null && return 0
    sleep 0.5
  done
  return 1
}
fail=0
check() { if wait_up "$1" "${2:-40}"; then echo "PASS: $1 is up"; else echo "FAIL: $1 not up"; fail=1; fi; }

"$TOOLS_SH_DIR/hub.sh" status >/dev/null || "$TOOLS_SH_DIR/hub.sh" start || exit 1
KEY="$("$HUBCTL" pubkey)"
echo "hub key: $KEY"

echo "== 1. WebSocket mode, universal token (system auto-created on first connect) =="
UTOK="$("$HUBCTL" universal-token 2>/dev/null)"
HUB_URL="$HUB_URL" TOKEN="$UTOK" KEY="$KEY" DATA_DIR="$WORK/ws-univ" DISABLE_SSH=true LOG_LEVEL=debug \
  bash -c 'mkdir -p "$DATA_DIR"; exec '"$AGENT"'' >"$WORK/agent-ws-univ.log" 2>&1 &
PIDS+=($!)
# universal-token systems are named by agent hostname
HN="$(hostname)"
check "$HN" 40
"$HUBCTL" systems

echo "== 2. WebSocket mode, per-system token =="
PTOK="smoke-token-$(date +%s)"
"$HUBCTL" add-system --host 127.0.0.1 --port 45999 --name ws-persystem --token "$PTOK"
HUB_URL="$HUB_URL" TOKEN="$PTOK" KEY="$KEY" DATA_DIR="$WORK/ws-sys" DISABLE_SSH=true LOG_LEVEL=debug \
  bash -c 'mkdir -p "$DATA_DIR"; exec '"$AGENT"'' >"$WORK/agent-ws-sys.log" 2>&1 &
PIDS+=($!)
check ws-persystem 40

echo "== 3. SSH mode (agent listens, hub dials) =="
"$HUBCTL" add-system --host 127.0.0.1 --port "$SSH_PORT" --name ssh-system
KEY="$KEY" LISTEN="127.0.0.1:$SSH_PORT" DATA_DIR="$WORK/ssh" LOG_LEVEL=debug \
  bash -c 'mkdir -p "$DATA_DIR"; exec '"$AGENT"'' >"$WORK/agent-ssh.log" 2>&1 &
PIDS+=($!)
check ssh-system 60

echo "== latest stored stats =="
"$HUBCTL" stats ws-persystem
"$HUBCTL" stats ssh-system
echo "agent logs in $WORK"
[ $fail = 0 ] && echo "SMOKE OK" || { echo "SMOKE FAILED"; exit 1; }
