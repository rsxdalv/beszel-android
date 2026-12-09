#!/usr/bin/env bash
# Capture what the REAL hub does over SSH:
#  (1) real hub -> recording proxy -> real Go agent  : banners + KEXINIT algorithm lists (plaintext part of SSH)
#  (2) real hub -> wirecap stub SSH agent             : auth user/method, channel requests, request bytes on stdin
# Requires a running hub (tools/hub.sh start) and a CombinedData CBOR to serve: $COMBINED (default golden file).
set -uo pipefail
. "$(dirname "$0")/lib.sh"
T="$BESZEL_TOOLS_DIR"; HUBCTL="$TOOLS_SH_DIR/hubctl"
OUT="$T/data/capture/ssh-hub"; rm -rf "$OUT"; mkdir -p "$OUT"
COMBINED="${COMBINED:-$TOOLS_SH_DIR/golden/combined-data-with-details.cbor}"
HUBKEY="$("$HUBCTL" pubkey)"
# remove leftovers from a previous run so names stay unique
for n in ssh-via-proxy ssh-stub; do "$HUBCTL" delete-system "$n" >/dev/null 2>&1 || true; done
cleanup() { kill $(jobs -p) 2>/dev/null; }
trap cleanup EXIT

# (1) proxy + real agent
KEY="$HUBKEY" LISTEN=127.0.0.1:45921 DATA_DIR="$T/data/cap-agent-sshhub" "$T/bin/beszel-agent" >"$OUT/agent.log" 2>&1 &
mkdir -p "$T/data/cap-agent-sshhub"; AP=$!
python3 "$TOOLS_SH_DIR/sshproxy.py" --listen 127.0.0.1:45922 --target 127.0.0.1:45921 --out "$OUT/proxy" --once >"$OUT/proxy.log" 2>&1 &
PP=$!
sleep 1
"$HUBCTL" add-system --host 127.0.0.1 --port 45922 --name ssh-via-proxy
# (2) stub agent
"$T/bin/wirecap" sshserver --listen 127.0.0.1:45923 --hubkey "$HUBKEY" --combined "$COMBINED" --out "$OUT" --name stub --lifetime 60s >"$OUT/stub.log" 2>&1 &
"$HUBCTL" add-system --host 127.0.0.1 --port 45923 --name ssh-stub
echo "waiting for hub to dial (hub waits ~11s before the first SSH dial for systems without a WebSocket)..."
for _ in $(seq 1 60); do
  "$HUBCTL" systems | grep -E "^ssh-via-proxy +up " >/dev/null && "$HUBCTL" systems | grep -E "^ssh-stub +up " >/dev/null && break
  sleep 1
done
"$HUBCTL" systems
sleep 2
kill $AP 2>/dev/null; wait $PP 2>/dev/null
echo "== proxy result =="; cat "$OUT/proxy.log" | cut -c1-600
echo "== stub transcript =="; python3 - "$OUT/stub.jsonl" <<'EOF'
import json,sys
for l in open(sys.argv[1]):
    r=json.loads(l); e={k:v for k,v in r.items() if k not in('seq','dir','kind','len','hex','diag','t_ms')}
    print(r['t_ms'],r['dir'],r['kind'],r.get('len'),json.dumps(e)[:200], r.get('diag','')[:200])
EOF
