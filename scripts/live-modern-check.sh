#!/usr/bin/env bash
# Checks this checkout against a real MCP 2026-07-28 client: the official
# Python SDK, in its default 'auto' mode (server/discover first, initialize
# only as a fallback). Not part of `bb test`: it needs uv, the network (to
# fetch the SDK once) and a running hive-mcp.
#
# Usage: scripts/live-modern-check.sh [log-dir]
#   log-dir  where the wire is recorded (default: a new temporary directory)
#
# Environment:
#   MCP_SDK_VERSION  version of the `mcp` package (default 2.3.0, the first
#                    line that speaks 2026-07-28)
#   BB_MCP_RUNTIME   cljw (default) or bb, as for start-bb-mcp.sh
#
# Exit status: 0 when the server answered in 2026-07-28 or later and every
# step succeeded.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOGS="${1:-$(mktemp -d -t bb-mcp-live-XXXXXX)}"
mkdir -p "$LOGS"

command -v uv >/dev/null 2>&1 || { echo "live-modern-check.sh: uv is not on PATH" >&2; exit 2; }

echo "wire log: $LOGS/live-in.jsonl, $LOGS/live-out.jsonl"
uv run --quiet --no-project --with "mcp==${MCP_SDK_VERSION:-2.3.0}" \
    python "$ROOT/scripts/live_modern_check.py" "$ROOT/start-bb-mcp.sh" "$LOGS"
