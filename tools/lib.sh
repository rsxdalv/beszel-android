# shared config for tools/*.sh  (source me)
export PATH="$PATH:/usr/local/go/bin"
export BESZEL_TOOLS_DIR="${BESZEL_TOOLS_DIR:-/home/user/beszel-tools}"
# read-only reference source (the unpacked beszel v0.21.2 tree)
export BESZEL_SRC="${BESZEL_SRC:-$(ls -d /home/user/refs/src/*/henrygd/beszel@v0.21.2 2>/dev/null | head -1)}"
export HUB_HOST="${HUB_HOST:-127.0.0.1}"
export HUB_PORT="${HUB_PORT:-8090}"
export HUB_URL="${HUB_URL:-http://${HUB_HOST}:${HUB_PORT}}"
export HUB_EMAIL="${HUB_EMAIL:-test@example.com}"
export HUB_PASSWORD="${HUB_PASSWORD:-beszel-test-pass-123}"
export HUB_DATA="${HUB_DATA:-$BESZEL_TOOLS_DIR/data/hub}"
TOOLS_SH_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export TOOLS_SH_DIR
