#!/usr/bin/env bash
# Start bb-mcp with project configuration
#
# Usage: start-bb-mcp.sh [/path/to/project [nrepl-port]]
#
# MCP clients run it with NO args through the anchor
# ~/.local/share/hive-mcp/bb-mcp/start-bb-mcp.sh (see `bb-mcp setup`): the
# project dir defaults to the client's cwd and the nREPL port to
# <project>/.nrepl-port, else 7910.
#
# Environment variables:
#   BB_MCP_PROJECT_DIR - Project directory (default: $1 or cwd)
#   BB_MCP_NREPL_PORT  - nREPL port (default: from .nrepl-port or $2)
#   BB_MCP_RUNTIME    - cljw (default) or bb
#   BB_MCP_TOOL_SCHEMA - compact (default) or full: compact advertises only each tool's core
#                        parameters and keep the rest accepted (bb-mcp.tools.hive.compact)
#   CLJW_BIN          - cljw binary (default: config.edn :runtimes :cljw :binary, then every cljw on PATH)
#   EMACS_SOCKET_NAME - Emacs daemon socket name for isolation (optional)
#   BB_MCP_CHANNELS   - 1 to arm the sixth-sense channel receptor (opt-in; off by
#                       default, so the session never polls the hive JVM). Pair
#                       with `claude --dangerously-load-development-channels server:<name>`
#   BB_MCP_SENSE_PARENT   - receptor parent filter (default: CLAUDE_SWARM_SLAVE_ID, else
#                           this session's caller id coordinator:<instance>; * or all = no filter)
#   BB_MCP_SENSE_PROJECTS / BB_MCP_SENSE_CLASSES - comma lists narrowing the senses
#                           (classes e.g. ask,blocked,completed,truncated,error)
#   BB_MCP_SENSE_POLL_MS  - poll interval (default 1000); BB_MCP_SENSE_REPLAY=1 skips priming
#   BB_MCP_SESSION_ID - session token of the caller id coordinator:<token> (default: the
#                       first 8 hex digits of the Claude Code session id read from
#                       $CLAUDE_SESSIONS_DIR/<client pid>.json, else the client pid)
#                       Where neither is set (token = the client pid), a client that
#                       stamps its thread on each call (Codex: _meta.threadId) is
#                       identified per thread instead: coordinator:<last 8 hex of it>
#   CLAUDE_SESSIONS_DIR - Claude Code session records (default ~/.claude/sessions)
#   BB_MCP_VERSION    - version answered as serverInfo.version (default: the newest
#                       release tag this checkout contains, +dev.g<sha> when its
#                       files differ from it; see scripts/version.sh)
#   BB_MCP_NO_UPDATE_CHECK - 1 turns off the one-line stderr notice printed when a
#                           newer bb-mcp release exists (checked at most once a day)

set -euo pipefail

# Get the directory where this script lives (bb-mcp root)
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Caller's invocation cwd (the Claude session's pwd) — captured BEFORE the
# explicit project-dir arg and the cd below erase it. Drives HCR scope
# resolution (kanban/memory default to this dir's .hive-project.edn).
export BB_MCP_CALLER_CWD="${BB_MCP_CALLER_CWD:-$PWD}"

PROJECT_DIR="${1:-${BB_MCP_PROJECT_DIR:-$(pwd)}}"
NREPL_PORT="${2:-${BB_MCP_NREPL_PORT:-}}"

# True when something accepts a TCP connection on 127.0.0.1:$1 within a second.
port_answers() {
    [[ "$1" =~ ^[0-9]+$ ]] || return 1
    timeout 1 bash -c "exec 3<>/dev/tcp/127.0.0.1/$1" 2>/dev/null
}

# Auto-detect nREPL port if not provided
PORT_FILE=""
if [[ -z "$NREPL_PORT" ]] && [[ -f "$PROJECT_DIR/.nrepl-port" ]]; then
    PORT_FILE="$PROJECT_DIR/.nrepl-port"
    NREPL_PORT=$(tr -d '[:space:]' < "$PORT_FILE")
fi

# A .nrepl-port outlives the REPL that wrote it. Say so at startup instead of
# letting the first clojure_eval without a port fail against a dead port. Hive
# tools, the guard, piggyback and the sense receptor are unaffected: they dial
# the hive-mcp host (HIVE_MCP_NREPL_PORT, else the deprecated
# BB_MCP_HIVE_NREPL_PORT, else 7910; its nREPL Unix socket first when present).
if [[ -n "$PORT_FILE" ]] && ! port_answers "$NREPL_PORT"; then
    echo "start-bb-mcp.sh: warning: $PORT_FILE names nREPL port $NREPL_PORT, which does not answer;" \
         "clojure_eval without a port will fail there. Hive tools use the hive-mcp port" \
         "(${HIVE_MCP_NREPL_PORT:-${BB_MCP_HIVE_NREPL_PORT:-7910}})." >&2
fi

export BB_MCP_PROJECT_DIR="$PROJECT_DIR"
export BB_MCP_NREPL_PORT="${NREPL_PORT:-}"

# Change to bb-mcp directory (where bb.edn is)
cd "$SCRIPT_DIR"

# Start bb-mcp on the selected runtime.
#
#   BB_MCP_RUNTIME=cljw  (default) ClojureWasm, classpath given explicitly
#   BB_MCP_RUNTIME=bb              babashka, using bb.edn for the classpath
#   CLJW_BIN                       cljw binary; then config.edn :runtimes :cljw
#                                  :binary (optional), then every `cljw` on PATH.
#                                  The first that exists and has cljw.net wins.
HIVE_CONFIG="${HIVE_MCP_CONFIG:-$HOME/.config/hive-mcp/config.edn}"

config_cljw_bin() {
    [[ -r "$HIVE_CONFIG" ]] || return 0
    grep -o ':runtimes[[:space:]]*{[^}]*:cljw[[:space:]]*{[^}]*:binary[[:space:]]*"[^"]*"' "$HIVE_CONFIG" \
        | tail -1 | grep -o '"[^"]*"$' | tr -d '"' || true
}

# True when the cljw binary provides cljw.net/connect (the nREPL client's socket).
cljw_has_net() {
    "$1" -e '(println (some? (resolve (quote cljw.net/connect))))' </dev/null 2>/dev/null | grep -qx true
}

# Candidate cljw binaries, in precedence order: CLJW_BIN, config.edn
# :runtimes :cljw :binary, then every `cljw` on PATH. No path is assumed.
cljw_candidates() {
    [[ -n "${CLJW_BIN:-}" ]] && echo "$CLJW_BIN"
    config_cljw_bin
    type -ap cljw 2>/dev/null || true
}

# Prints the first candidate that exists and provides cljw.net/connect;
# reports each rejected candidate on stderr with the reason.
resolve_cljw() {
    local c path
    while IFS= read -r c; do
        [[ -n "$c" ]] || continue
        path="$(command -v "$c" 2>/dev/null || true)"
        if [[ -z "$path" || ! -x "$path" ]]; then
            echo "start-bb-mcp.sh: cljw candidate '$c' not found or not executable, skipping." >&2
        elif cljw_has_net "$path"; then
            echo "$path"
            return 0
        else
            echo "start-bb-mcp.sh: '$path' does not provide cljw.net/connect, skipping." >&2
        fi
    done < <(cljw_candidates | awk '!seen[$0]++')
    return 1
}

# The session token bb-mcp stamps into its caller id (`coordinator:<token>`):
# the Claude Code session id's first 8 hex digits, stable when the session
# moves to another process, else the client pid ($PPID). A launcher-set
# BB_MCP_SESSION_ID always wins. See scripts/session-id.sh.
# shellcheck source=scripts/session-id.sh
. "$SCRIPT_DIR/scripts/session-id.sh"
#
# BB_MCP_SESSION_SOURCE says where the token came from, so the server knows
# whether a client's per-thread stamp (`_meta.threadId` on tools/call, which
# Codex sends) may stand in for it: env (the caller set BB_MCP_SESSION_ID),
# claude (a Claude Code session record) or pid (neither). Only pid yields.
export_session_id() {
    if [[ -n "${BB_MCP_SESSION_ID:-}" ]]; then
        export BB_MCP_SESSION_SOURCE="${BB_MCP_SESSION_SOURCE:-env}"
        return 0
    fi
    BB_MCP_SESSION_ID="$(claude_session_token "$PPID")"
    if [[ "$BB_MCP_SESSION_ID" == "$PPID" ]]; then
        BB_MCP_SESSION_SOURCE=pid
    else
        BB_MCP_SESSION_SOURCE=claude
    fi
    export BB_MCP_SESSION_ID BB_MCP_SESSION_SOURCE
}

# The release this checkout runs, answered as serverInfo.version. Resolved
# here because cljw has no subprocess. A launcher-set BB_MCP_VERSION wins.
# shellcheck source=scripts/version.sh
. "$SCRIPT_DIR/scripts/version.sh"
export_version() {
    [[ -n "${BB_MCP_VERSION:-}" ]] || BB_MCP_VERSION="$(bb_mcp_checkout_version "$SCRIPT_DIR")"
    export BB_MCP_VERSION
}

start_bb() {
    export_version
    export_session_id
    exec bb -m bb-mcp.core
}

# The release notice needs a subprocess (git ls-remote), which cljw lacks, so
# on cljw it runs as a detached `bb-mcp notice` beside the server: stdin and
# stdout closed (stdout is the MCP channel), stderr shared. It never delays the
# exec below, and BB_MCP_RELEASE_NOTICE tells the server it was already done.
start_release_notice() {
    case "${BB_MCP_NO_UPDATE_CHECK:-}" in ""|0|false|FALSE) ;; *) return 0 ;; esac
    command -v bb >/dev/null 2>&1 || return 0
    export BB_MCP_RELEASE_NOTICE=launcher
    (bb "$SCRIPT_DIR/bb-mcp" notice </dev/null >/dev/null &) || true
}

start_cljw() {
    export_version
    export_session_id
    start_release_notice
    # -A:cljw, not -cp src: cljw ignores bb.edn, and -cp takes directories only,
    # so library deps (propolis and its malli) reach it through the :cljw alias
    # of deps.edn, whose :paths already names src.
    exec "$1" -A:cljw -m bb-mcp.core
}

RUNTIME="${BB_MCP_RUNTIME:-cljw}"
RUNTIME_EXPLICIT="${BB_MCP_RUNTIME:+yes}"

case "$RUNTIME" in
    cljw)
        if CLJW="$(resolve_cljw)"; then
            start_cljw "$CLJW"
        fi
        echo "start-bb-mcp.sh: no usable cljw (with cljw.net/connect); the nREPL client cannot run on cljw." >&2
        if [[ -n "${CLJW_BIN:-}" ]] || ! command -v bb >/dev/null 2>&1; then
            echo "start-bb-mcp.sh: build ClojureWasm main (zig build -Dwasm -Doptimize=ReleaseFast), or set CLJW_BIN, or run with BB_MCP_RUNTIME=bb." >&2
            exit 3
        fi
        echo "start-bb-mcp.sh: falling back to babashka." >&2
        start_bb
        ;;
    bb)
        start_bb
        ;;
    *)
        echo "start-bb-mcp.sh: unknown BB_MCP_RUNTIME '${BB_MCP_RUNTIME}' (want bb or cljw)" >&2
        exit 2
        ;;
esac
