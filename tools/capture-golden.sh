#!/usr/bin/env bash
# Capture golden wire vectors from the REAL Go agent using wirecap stub hubs / ssh client.
# Output: $BESZEL_TOOLS_DIR/data/capture/{ws-*,ssh-*}/  (raw, incl. agent logs)
# Curated, small copies are committed under tools/golden/ by hand (see docs/HARNESS.md).
# Uses a throwaway fixed hub key: tools/golden/test_hub_ed25519{,.pub}
set -uo pipefail
. "$(dirname "$0")/lib.sh"
T="$BESZEL_TOOLS_DIR"
WC="$T/bin/wirecap"
AGENT="$T/bin/beszel-agent"
GOLD="$TOOLS_SH_DIR/golden"
KEYFILE="$GOLD/test_hub_ed25519"
PUB="$(cat "$GOLD/test_hub_ed25519.pub")"
CAP="$T/data/capture"
WSPORT="${WSPORT:-8099}"
TOKEN="golden-token-0001"
rm -rf "$CAP"; mkdir -p "$CAP"

run_ws() { # scenario [extra agent env...]
  local sc="$1"; local d="$CAP/ws-$sc"; mkdir -p "$d"
  "$WC" stubhub --listen "127.0.0.1:$WSPORT" --key "$KEYFILE" --token "$TOKEN" --out "$d" --scenario "$sc" >"$d/stubhub.log" 2>&1 &
  local hp=$!
  sleep 0.7
  rm -rf "$T/data/cap-agent-$sc"; mkdir -p "$T/data/cap-agent-$sc"
  HUB_URL="http://127.0.0.1:$WSPORT" TOKEN="$TOKEN" KEY="$PUB" DATA_DIR="$T/data/cap-agent-$sc" SYSTEM_NAME="golden-agent" \
    DISABLE_SSH=true timeout "${3:-60}" "$AGENT" >"$d/agent.log" 2>&1 &
  local ap=$!
  wait $hp 2>/dev/null
  kill $ap 2>/dev/null; wait $ap 2>/dev/null
  echo "ws scenario $sc done -> $d"
}

echo "== WebSocket scenarios against the real Go agent =="
run_ws happy
run_ws badsig
run_ws noverify
run_ws actions

echo "== SSH: stub hub client against the real Go agent (SSH mode) =="
SSHPORT="${SSHPORT:-45911}"
d="$CAP/ssh"; mkdir -p "$d"
rm -rf "$T/data/cap-agent-ssh"; mkdir -p "$T/data/cap-agent-ssh"
KEY="$PUB" LISTEN="127.0.0.1:$SSHPORT" DATA_DIR="$T/data/cap-agent-ssh" SYSTEM_NAME=golden-agent timeout 120 "$AGENT" >"$d/agent.log" 2>&1 &
AP=$!
sleep 1.5
c() { "$WC" sshclient --addr "127.0.0.1:$SSHPORT" --key "$KEYFILE" --out "$d" "$@" >>"$d/sshclient.log" 2>&1; }
c --name ssh-getdata-details   --mode request --details=true  --cache 60000
c --name ssh-getdata-nodetails --mode request --details=false --cache 60000
c --name ssh-legacy-cbor       --mode legacy  --hubversion 0.12.0
c --name ssh-legacy-json       --mode legacy  --hubversion 0.11.0
c --name ssh-nostdin-0.21      --mode legacy  --hubversion 0.21.2
c --name ssh-checkfingerprint  --mode request --action 1
c --name ssh-unknown-action    --mode request --action 99
c --name ssh-garbage           --mode raw --hex ff00ff00
kill $AP 2>/dev/null; wait $AP 2>/dev/null
echo "ssh capture done -> $d"

echo "== REAL hub -> pyagent (records the real hub's request bytes; needs a running hub) =="
if "$TOOLS_SH_DIR/hub.sh" status >/dev/null 2>&1; then
  d="$CAP/realhub"; mkdir -p "$d"
  HK="$("$TOOLS_SH_DIR/hubctl" pubkey)"
  echo "$HK" >"$d/hub_pubkey.txt"
  # (a) universal token (NeedSysInfo=true)  (b) per-system token (NeedSysInfo=false)
  UT="$("$TOOLS_SH_DIR/hubctl" universal-token 2>/dev/null)"; echo "$UT" >"$d/universal_token.txt"
  python3 "$TOOLS_SH_DIR/pyagent/pyagent.py" --hub-url "$HUB_URL" --token "$UT" --key "$HK" --name golden-univ \
    --state-dir "$d/state-univ" --session 6 --log "$d/realhub-universal.jsonl" >"$d/realhub-universal.out" 2>&1
  PT="golden-persystem-token-1"; echo "$PT" >"$d/persystem_token.txt"
  "$TOOLS_SH_DIR/hubctl" add-system --host 127.0.0.1 --port 45876 --name golden-persys --token "$PT" >/dev/null
  python3 "$TOOLS_SH_DIR/pyagent/pyagent.py" --hub-url "$HUB_URL" --token "$PT" --key "$HK" --name golden-persys \
    --state-dir "$d/state-persys" --session 6 --log "$d/realhub-persystem.jsonl" >"$d/realhub-persystem.out" 2>&1
  echo "real-hub capture done -> $d"
else
  echo "hub not running; skipped (start it with tools/hub.sh start)"
fi
