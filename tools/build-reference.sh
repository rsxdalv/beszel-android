#!/usr/bin/env bash
# Build the real Beszel hub + agent (v0.21.2) from source, CGO off, placeholder web UI.
# Output: $BESZEL_TOOLS_DIR/bin/{beszel-hub,beszel-agent}; writable source copy in $BESZEL_TOOLS_DIR/src/beszel
set -euo pipefail
. "$(dirname "$0")/lib.sh"
SRC="$BESZEL_TOOLS_DIR/src/beszel"
mkdir -p "$BESZEL_TOOLS_DIR"/{bin,src,data}
if [ ! -f "$SRC/go.mod" ]; then
  [ -d "$BESZEL_SRC" ] || { echo "reference source not found: $BESZEL_SRC" >&2; exit 1; }
  rm -rf "$SRC"; cp -r "$BESZEL_SRC" "$SRC"; chmod -R u+w "$SRC"
fi
cd "$SRC"
# Placeholder frontend (hub embeds internal/site/dist via go:embed)
mkdir -p internal/site/dist
if [ ! -f internal/site/dist/index.html ]; then
  cat > internal/site/dist/index.html <<'HTML'
<!doctype html><html><head><meta charset="utf-8"><title>Beszel (test hub)</title></head>
<body><h1>Beszel test hub</h1><p>Placeholder UI. API: /api/beszel/*, /api/collections/*</p></body></html>
HTML
fi
export CGO_ENABLED=0 GOTOOLCHAIN="${GOTOOLCHAIN:-auto}"
go build -trimpath -ldflags "-w -s" -o "$BESZEL_TOOLS_DIR/bin/beszel-hub"   ./internal/cmd/hub
go build -trimpath -ldflags "-w -s" -o "$BESZEL_TOOLS_DIR/bin/beszel-agent" ./internal/cmd/agent
# wire-capture helper (built inside the beszel module so it can import its internal packages)
if [ -d "$TOOLS_SH_DIR/wirecap" ]; then
  mkdir -p internal/cmd/wirecap
  cp "$TOOLS_SH_DIR"/wirecap/*.go internal/cmd/wirecap/
  go build -trimpath -o "$BESZEL_TOOLS_DIR/bin/wirecap" ./internal/cmd/wirecap
fi
ls -l "$BESZEL_TOOLS_DIR"/bin
"$BESZEL_TOOLS_DIR/bin/beszel-agent" -v || true
"$BESZEL_TOOLS_DIR/bin/beszel-hub" --version || true
