# bb-mcp

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/bb-mcp.svg)](https://clojars.org/io.github.hive-agi/bb-mcp)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/bb-mcp)](https://cljdoc.org/d/io.github.hive-agi/bb-mcp/CURRENT)
[![release](https://github.com/hive-agi/bb-mcp/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/bb-mcp/actions/workflows/release.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)

<!-- /hive-badges -->

Lightweight MCP (Model Context Protocol) server that bridges Claude Code and
Codex to the hive-mcp JVM over nREPL. It runs on
[ClojureWasm](https://github.com/clojurewasm/ClojureWasm) (`cljw`, the
default) or on [Babashka](https://babashka.org/) (`bb`), from the same source.

## OpenClaw ACP

`bb-mcp.acp` is a portable `.cljc` JSON-RPC client for OpenClaw's ACP
methods: `initialize`, `session/new`, `session/load`, `session/prompt`, and
`session/cancel`. It accepts an injected `exchange!` function, so the same
message layer works over bb-mcp stdio, the cljw TCP adapter, JVM sockets, or a
ClojureScript transport. `hive-claw` should consume this seam instead of
inventing a second ACP wire format.

## Why bb-mcp?

**The Problem:** Running multiple Claude Code instances (e.g., swarm agents) each with their own JVM-based MCP server consumes massive resources.

**The Solution:** bb-mcp is a lightweight **multiplexer**: every client gets a
small bb-mcp head, and all heads share ONE hive-mcp JVM. With N clients you pay
for one JVM plus N heads instead of N JVMs.

### Key Metrics

One head, measured 2026-10-22 on Linux x86_64 (cljw v1.15.3, babashka
v1.13.224), three runs each against a running hive-mcp, on a loaded host, so
read the ratios rather than the exact times:

| Per head | cljw (default) | bb |
|----------|----------------|----|
| Peak memory (RSS) | **~54MB** | ~129MB |
| Process start to `initialize` reply (connects to hive-mcp, loads its tools) | 164-506ms, median 288ms | 320-383ms, median 370ms |
| `tools/list` (73KB of JSON) | 9-16ms | **4ms** |
| `clojure_eval` `(+ 1 2)` round trip, median | 37-59ms | 39-47ms |
| `clojure_eval` returning ~110KB | **44-92ms** | 70-163ms |

Per-call time is dominated by the nREPL round trip and hive-mcp itself, so the
two runtimes feel the same in use. Memory is where they differ, and the RSS
column overstates bb's cost for a fleet:

| Fresh head | cljw | bb |
|------------|------|----|
| Binary | 9.4MB | 90.5MB |
| Runtime alone (`-e nil`), peak RSS | 13.7MB | 63.2MB |
| Private (anonymous) memory | ~46MB | ~75MB |
| File-backed, shared by every process of that binary | ~1MB | ~51MB |

bb is a GraalVM native image: its binary carries a pre-built heap of every
bundled namespace, and about 51MB of it is mapped from the file and shared
between bb heads. cljw's binary is code only and its runtime loads into a
compact private heap. So ten fresh heads cost ~0.5GB on cljw against ~0.8GB on
bb (10 × 75MB + 51MB once), on top of the one shared JVM.

cljw's memory is nearly all private and grows with traffic: four long-lived
cljw heads measured 32, 68, 88 and 219MB of private memory, the largest after
3 hours of a busy session. The saving is largest for many short-lived heads.

### Use Case: Claude Swarm

When running swarm agents (multiple Claudes working in parallel), each agent
needs an MCP connection to hive. Without bb-mcp, you'd need a JVM per agent.
With bb-mcp:

- **1 hive-mcp** (JVM) serves memory, kanban, swarm, git and the Emacs integration
- **N bb-mcp** heads (cljw by default, or bb) multiplex to it
- All agents share tools, memory, kanban and git through the single JVM

## Architecture

```
                    bb-mcp Instances              Shared JVM
                    ┌──────────────┐
  Claude 1 ───────▶ │   bb-mcp     │──┐
                    └──────────────┘  │
                    ┌──────────────┐  │     ┌─────────────────┐
  Claude 2 ───────▶ │   bb-mcp     │──┼────▶│   hive-mcp     │
                    └──────────────┘  │     │   (nREPL:7910)  │
                    ┌──────────────┐  │     └────────┬────────┘
  Claude 3 ───────▶ │   bb-mcp     │──┘              │
                    └──────────────┘                 ▼
                   ~54MB each (cljw)           ┌─────────────┐
                                               │    Emacs    │
                                               └─────────────┘
```

**Data Flow:**
1. Claude Code connects to bb-mcp via MCP protocol (stdio)
2. bb-mcp serves its native tools itself: `bash` and `clojure_eval` (on cljw,
   `bash` runs inside hive-mcp; see [Runtimes](#runtimes-cljw-and-bb))
3. Every other tool is forwarded to hive-mcp via nREPL on port 7910
4. hive-mcp executes elisp in Emacs via emacsclient where a tool needs it

## Runtimes: cljw and bb

`start-bb-mcp.sh` picks the runtime from `BB_MCP_RUNTIME`, `cljw` by default:

1. It looks for a cljw binary in `CLJW_BIN`, then config.edn
   `:runtimes :cljw :binary`, then every `cljw` on PATH, and takes the first one
   that provides `cljw.net/connect` (the TCP client the nREPL connection uses).
2. It runs `cljw -A:cljw -m bb-mcp.core` (the `:cljw` alias of `deps.edn`
   carries the library dependencies).
3. With no usable cljw it falls back to `bb -m bb-mcp.core`, unless you asked
   for cljw explicitly via `CLJW_BIN` or babashka is missing (then it exits 3).

Install cljw with `brew install clojurewasm/tap/cljw`, or take a release
tarball from [ClojureWasm releases](https://github.com/BuddhiLW/ClojureWasm/releases)
(each one ships `SHA256SUMS` and a signed build attestation). v1.15.3 is the
version measured above.

What differs on cljw:

| | cljw | bb |
|---|---|---|
| nREPL socket | `cljw.net/connect` | `java.net.Socket` |
| JSON | cljw's `clojure.data.json` | cheshire |
| `bash` tool | runs **inside hive-mcp**: cljw has no subprocess, so the command goes over the nREPL socket the head already holds. `tools/list` is the same on both, but on cljw `bash` needs the backend up. | runs locally in the head |
| Release notice | a detached `bb bb-mcp notice` beside the server (it needs `git ls-remote`) | in process |
| `bb-mcp setup`, `bb test`, `bb doctor` | run on bb | run on bb |
| Test suites | `bb test:cljw` runs them on cljw, one process per suite | `bb test` |

So babashka stays a prerequisite even when every head runs on cljw.

`bb test:cljw` (`scripts/test-cljw.sh`) names every suite it does not run:
the suites whose subject is a babashka primitive are skipped by name, and a
portable suite that cljw cannot load fails the run. CI runs it beside
`bb test` on every push to `staging` and `main`.

## Prerequisites

- [ClojureWasm](https://github.com/clojurewasm/ClojureWasm) (`cljw`), the default runtime (see [Runtimes](#runtimes-cljw-and-bb))
- [Babashka](https://babashka.org/) v1.3+ (required: `bb-mcp setup`, the release notice, tests, and the `bb` runtime)
- [ripgrep](https://github.com/BurntSushi/ripgrep) (for the grep tool)
- [hive-mcp](https://github.com/hive-agi/hive-mcp), the JVM backend bb-mcp talks to, serving nREPL (default port 7910)

## Installation

Install with `curl -fsSL https://hive-mcp.com/install.sh | sh` then `hive setup`.
`hive setup` installs bb-mcp, publishes it at `~/.local/share/hive-mcp/bb-mcp`,
and registers `hive` with your MCP clients (Claude Code, Codex) through bb-mcp.
Already have bb-mcp checked out somewhere? Run `<that checkout>/bb-mcp setup`:
wherever bb-mcp lives becomes the reference. Verify with `bb-mcp setup --check`.

### The reference: one anchor for every client

Wherever bb-mcp is checked out is the reference. `bb-mcp setup` publishes it at
one well-known anchor, a symlink:

```
~/.local/share/hive-mcp/bb-mcp  ->  <your bb-mcp checkout>
```

Every MCP client launches hive through the anchor, never through a
user-specific checkout path, so moving or switching the checkout is one rerun
of `bb-mcp setup` and no client config changes.

### `bb-mcp setup`

```bash
<checkout>/bb-mcp setup [--client claude|codex|all] [--scope user|project] \
                        [--port N] [--dry-run] [--check] [--json]
# or, from the checkout:
bb setup [same options]
```

Every step is idempotent and reported as a row (`ok`, `changed`, `planned`,
`skipped`, `refused`, `failed`):

| Step | What it does |
|------|--------------|
| `anchor` | Creates `~/.local/share/hive-mcp/` and the symlink to this checkout. A symlink pointing elsewhere is replaced and its previous target reported. A real directory or file at the anchor is refused, never deleted. |
| `claude:user` | Default when the `claude` CLI is on PATH: `claude mcp remove --scope user hive`, then `claude mcp add --scope user hive -- ~/.local/share/hive-mcp/bb-mcp/start-bb-mcp.sh` (with `-e BB_MCP_NREPL_PORT=N` under `--port`). |
| `claude:project` | With `--scope project`, run from a project dir: writes or merges `.mcp.json` in the cwd with the literal `${HOME}/.local/share/hive-mcp/bb-mcp/start-bb-mcp.sh` command, keeping every other server. |
| `codex` | When `~/.codex` exists (or `--client codex`): upserts `[mcp_servers.hive]` in `~/.codex/config.toml` with the expanded anchor path, keeping every other table and comment, after backing the file up once as `config.toml.bak-<timestamp>`. |

Your own env vars on an existing hive entry (for example `BB_MCP_RUNTIME`)
are kept. `HIVE_MCP_DIR` is removed (a client entry must not pin a checkout;
see [the socket section](#the-hive-mcp-nrepl-unix-socket) for its one use), and
`BB_MCP_NREPL_PORT` is set only when you pass `--port`. `--dry-run` prints the
plan, ops included, without writing anything.

`bb-mcp setup --check` verifies that the anchor resolves to a directory with
an executable `start-bb-mcp.sh`, that babashka is on PATH, and that each
detected client's hive entry points at the anchor (flagging stale paths such as
the real checkout, another user's home, leftover `HIVE_MCP_DIR` or pinned
`args`). It also reports whether an nREPL answers on the resolved port (a
warning only), and whether a newer bb-mcp release exists (an `update` row,
also a warning only). It exits non-zero when a check fails.

### Updates

Clients launch bb-mcp through the anchor, so an update is a fast-forward of the
checkout it points at: `hive update` (refuses a checkout with local changes or
off its tracked branch, then runs `bb-mcp setup --check`), or `git pull` in the
checkout. On startup bb-mcp compares its `VERSION` with the newest `v*` release
tag of `https://github.com/hive-agi/bb-mcp` and, when behind, prints one line
on stderr (never stdout, the MCP channel):

```
bb-mcp 1.2.29 -> 1.2.30 available: run hive update (or git pull in <checkout>)
```

The lookup (`git ls-remote`, bounded to 2 s) runs in the background and never
delays or breaks startup; offline it says nothing. The answer is cached for 24 h
in `${XDG_CACHE_HOME:-~/.cache}/hive-mcp/bb-mcp-latest.edn`. On the cljw runtime
`start-bb-mcp.sh` runs it as `bb-mcp notice` beside the server.
`BB_MCP_NO_UPDATE_CHECK=1` turns it off.

### Release notes

- **Unreleased: Content-Length counts UTF-8 bytes.** On
  the MCP stdio transport, a message framed with a `Content-Length` header is
  now read as that many UTF-8 bytes, as the spec says; earlier releases
  counted characters. Newline-delimited JSON and ASCII-only bodies are
  unaffected. A client that counted characters and sent non-ASCII text with
  `Content-Length` framing was relying on the old bug and must be fixed to
  send the byte length.

### Manual configuration

For a client that expands env vars in its JSON config (Claude Code's
`.mcp.json` does):

```json
{
  "mcpServers": {
    "hive": {
      "command": "${HOME}/.local/share/hive-mcp/bb-mcp/start-bb-mcp.sh"
    }
  }
}
```

For a client without expansion, write the expanded absolute path of the anchor
(`/home/<you>/.local/share/hive-mcp/bb-mcp/start-bb-mcp.sh`), never the path of
the real checkout. No args are needed, and env only when non-default. See
[`examples/mcp.json.example`](examples/mcp.json.example).

### The backend

bb-mcp is a **client**: it connects to an nREPL the hive-mcp JVM is already
serving, and it does not spawn or respawn one. Start the hive-mcp backend
(nREPL on 7910 by default) yourself; `hive setup` documents how. When it is
down, every tool call fails with `could not connect to 'localhost:7910'` until
the backend is started. That message means the backend, not the arguments of
the call that reported it.

## Configuration

### Project and nREPL port resolution

`start-bb-mcp.sh` takes no arguments. The project directory defaults to the
client's cwd, and the nREPL port is resolved in this order:

1. **Explicit parameter**: `port` in a tool call
2. **Environment variable**: `BB_MCP_NREPL_PORT`
3. **.nrepl-port file**: in `BB_MCP_PROJECT_DIR` (the client's cwd by default)
4. **Default**: port 7910 (hive-mcp)

### Environment Variables

| Variable | Description | Default |
|----------|-------------|---------|
| `BB_MCP_RUNTIME` | `cljw` (ClojureWasm) or `bb` (babashka). cljw falls back to bb when no usable cljw is found. | `cljw` |
| `BB_MCP_NREPL_PORT` | nREPL port `clojure_eval` uses when a call names none: a project's REPL, not the hive-mcp host (that is `HIVE_MCP_NREPL_PORT`) | `<project>/.nrepl-port`, else 7910 |
| `HIVE_MCP_NREPL_PORT` | nREPL port the forwarded hive tools, tool loading and MCP resources dial. Never read from `.nrepl-port` or `BB_MCP_NREPL_PORT`, so a project's own REPL is not mistaken for the hive host | 7910 |
| `BB_MCP_HIVE_NREPL_PORT` | Deprecated alias of `HIVE_MCP_NREPL_PORT`, read only when that is unset; prints one stderr warning per process | unset |
| `HIVE_MCP_NREPL_SOCKET` | Path of hive-mcp's nREPL Unix socket (see [The hive-mcp nREPL Unix socket](#the-hive-mcp-nrepl-unix-socket)) | discovered |
| `BB_MCP_PROJECT_DIR` | Project directory (scopes tools; holds `.nrepl-port`) | the client's cwd |
| `BB_MCP_TOOL_SCHEMA` | `compact` advertises each tool's core parameters and still accepts the rest (per-command params on demand via `command='carto describe' of='<cmd>'`); `full` advertises every tool parameter | `compact` |
| `BB_MCP_NO_UPDATE_CHECK` | `1` turns off the startup release notice (see [Updates](#updates)) | off |
| `BB_MCP_EXTENSIONS` | Comma-separated `ns/init-fn` names, each called once before the server reads its first message (see [Extensions](#extensions)) | unset |
| `BB_MCP_VERSION` | Version answered as `serverInfo.version` in `initialize` and `server/discover` | resolved by `start-bb-mcp.sh`: the newest release tag the checkout contains, with `+dev.g<sha>` when its files differ from that release; without the launcher, the `VERSION` file |
| `CLJW_BIN` | cljw binary for the cljw runtime | config.edn `:runtimes :cljw :binary`, then `cljw` on PATH |

Set these in the client's server entry only when you need a non-default
value. Never put `HIVE_MCP_DIR` in an MCP client config: `bb-mcp setup`
removes it. The server reads it for one thing only, finding the nREPL socket,
and only from the environment it inherits.

`BB_MCP_NREPL_PORT` is unchanged and is a different thing: it is the project
port `clojure_eval` uses, never the hive-mcp host's port.

### The hive-mcp nREPL Unix socket

Calls that land in the hive-mcp host (forwarded tools, tool loading,
resources, guard, piggyback, the sense receptor, and `clojure_eval` when it
resolves to the hive port) dial hive-mcp's nREPL Unix socket when one is
found, else TCP on the hive port. The socket is chosen in this order:

1. `HIVE_MCP_NREPL_SOCKET` is set: that socket.
2. Else, when the port came from `HIVE_MCP_NREPL_PORT` (or its deprecated
   alias `BB_MCP_HIVE_NREPL_PORT`): no socket, TCP only. The port was pointed
   at a JVM of your choosing, and a socket on disk may belong to another one.
3. Else (the default port 7910): `<HIVE_MCP_DIR>/.nrepl-socket`, then
   `$XDG_RUNTIME_DIR/hive/mcp-nrepl.sock` (or `<tmpdir>/hive-<uid>/mcp-nrepl.sock`)
   when it exists, then TCP.

The `<HIVE_MCP_DIR>/.nrepl-socket` step applies only when `HIVE_MCP_DIR` is
exported in the environment the client starts bb-mcp from. `bb-mcp setup`
never writes it into a client entry, so a client that does not inherit your
shell skips this step and uses the standard path or `HIVE_MCP_NREPL_SOCKET`.

A socket that cannot be connected (missing, refused, connect timeout) falls
back to TCP within the call's timeout, and bb-mcp says so once per socket on
stderr. Once the request has been sent on the socket there is no TCP
fallback: retrying would evaluate the code twice; a failure after that names
the socket. With no socket found, bb-mcp talks TCP exactly as before.

The connect wait is bounded on the babashka runtime: 2 s, or half the call's
timeout when that is shorter. The ClojureWasm runtime has no connect bound.
A missing or refused socket still fails at once there; only a listener whose
backlog is full can make the connect wait.

### MCP protocol revisions

bb-mcp answers these revisions of the Model Context Protocol, newest first:
`2026-07-28`, `2025-11-25`, `2025-06-18`, `2025-03-26`, `2024-11-05`. The
revision table and the result shapes come from
[propolis](https://github.com/hive-agi/propolis).

| Revisions | How the revision is agreed |
|-----------|----------------------------|
| `2024-11-05` to `2025-11-25` | Once, by `initialize`. The client gets the revision it asked for when it is one of these, else `2025-11-25`. |
| `2026-07-28` | Per request. There is no handshake: a request names the revision in `params._meta["io.modelcontextprotocol/protocolVersion"]` and is answered in it. `server/discover` returns what `initialize` used to. A version bb-mcp does not answer this way gets error `-32022` with the served list. |

One connection serves both: a request that names `2026-07-28` is answered in
it whatever `initialize` agreed, and every other request in the session's
revision. Details:

- `ping` is answered in the handshake revisions. `2026-07-28` removed `ping`
  and `initialize`; there they are answered with method-not-found.
- A JSON-RPC batch (`2025-03-26`) is answered as one batch, in order. Its
  calls run one after another, not on the worker pool.
- `subscriptions/listen` (`2026-07-28`) is acknowledged. `toolsListChanged`
  is granted only when an [extension](#extensions) has registered a tool
  source; nothing else is ever granted, because prompts and resources do not
  change. A `notifications/cancelled` naming the listen request closes the
  subscription: nothing more is sent on it.
- A tool definition carries `title`, `annotations` and `outputSchema` only
  on the revisions that define each field, and only for a tool that declares
  it. The native tools declare a title and hints; a forwarded tool carries
  whatever hive-mcp declares for it.
- A tool result is one text block. A tool whose outcome carries a structured
  value also gets `structuredContent` beside the text, on `2025-06-18` and
  later. A forwarded tool gets it when hive-mcp declares an `outputSchema`
  for the tool and its handler returns a `structuredContent`. The piggyback
  blocks (`HIVEMIND`, `MEMORY`, `TOOLRESULT`) always stay in the text block,
  never in the structured value.

`2026-07-28` is checked against the official Python SDK client:
`scripts/live-modern-check.sh` runs it in its default `auto` mode against
this checkout and prints the negotiated revision, the server version, the
tool count, one `bash` call and the `subscriptions/listen` acknowledgement.
It needs `uv` and a running hive-mcp.

### Prompts and instructions

The server advertises `capabilities.prompts` (`listChanged: false`) and
offers three MCP prompts, which most clients show as slash commands. Each is
short and points at the hive skills (`skill://hive-getting-started`, the MCP
skills extension) for the longer form:

| Prompt | Arguments | What it does |
|--------|-----------|--------------|
| `hive-start` | none | First-run tour: what hive is, then literal calls: `project command="config doctor"`, `project command="workflow catchup" directory=<repo>`, `memory command="search"`, `memory command="add"`, `project command="kanban list"`, closing with `project command="workflow wrap"`. |
| `hive-catchup` | `directory` (optional) | Calls `project command="workflow catchup" directory=<repo>` on the repo named, or says to name it. |
| `hive-wrap` | none | Calls `project command="workflow wrap"` after the work is committed and the kanban card is in review. |

Every prompt ends with the longer form, in two forms: the SEP-2640 skill URI
`skill://hive-getting-started/SKILL.md` for a client that serves skills, and a
`memory command="search" query="getting started"` fallback that works on a
server serving none (bb-mcp serves no `skill://` resources itself).

`prompts/list` returns their descriptors (`name`, `description`, `arguments`);
`prompts/get` renders one to a single `user`-role text message. The catalogue
is data in `bb-mcp.prompts`. An unknown prompt name is a `-32602`
invalid-params error naming the known prompts, and a missing required argument
is refused the same way. `prompts/list` carries the `2026-07-28` list fields
(`resultType`, `ttlMs`, `cacheScope`) on that revision; `prompts/get` carries
`resultType` only, because `GetPromptResult` is a `Result`, not a
`CacheableResult`.

The `instructions` field (the first text a new agent reads) opens with a short
preamble before the per-tool route map: ask the user to run the prompt
`/hive-start` (MCP prompts are user-invoked, so an agent cannot run one
itself), or call `project command="workflow catchup" directory=<repo>`;
tool schemas are deferred in some clients, so load one before calling it;
`project command="config doctor"` checks the machine and
`project command="workflow wrap"` closes the session. `BB_MCP_INSTRUCTIONS=off`
turns the whole instructions field off, preamble included.

### Extensions

An extension adds tools to a head without changing bb-mcp. Set
`BB_MCP_EXTENSIONS` to a comma-separated list of `namespace/init-fn` names.
Each init fn takes no arguments and is called once, before the server reads
its first message. An init fn that fails or does not resolve is logged on
stderr and skipped; the server still starts. The namespace must be on the
runtime's classpath (for the cljw runtime: in the `:cljw` alias of
`deps.edn`).

An init fn registers a tool source with `bb-mcp.tool-sources`:

```clojure
(ns my.extension
  (:require [bb-mcp.tool :as tool]
            [bb-mcp.tool-sources :as tool-sources]))

(defn init! []
  (tool-sources/register!
   ::my-tools
   (fn [] [(tool/native-tool {:name "hello"
                              :description "Say hello"
                              :schema {:type "object" :properties {}}}
                             (fn [_args] {:result "hello" :error? false}))])
   {:guarded? true}))
```

- The source is a zero-arg fn returning tools. It is called on every
  `tools/list` and every call, so its list may change over time. When it
  does, call `tool-sources/notify-list-changed!` and the client is told.
- The built-in tools come first and their names win: an extension can add a
  tool, never replace `bash`, `clojure_eval` or a hive tool.
- `:guarded? true` makes this head judge the source's tools with the guard,
  queue them under `async`, and append piggyback blocks, as it does for its
  native tools. Leave it out for tools that go through hive-mcp's own gate.
- With a source registered, `initialize` and `server/discover` advertise
  `tools.listChanged: true`. With none, nothing changes.

### Skills over MCP

bb-mcp serves [Agent Skills](https://agentskills.io/specification) to any MCP
client through the standard skills extension, `io.modelcontextprotocol/skills`
([SEP-2640](https://modelcontextprotocol.io/seps/2640-skills-extension),
specification `ext-skills` beta). Without it, skills reach only Claude Code,
through `~/.claude/skills`; with it, Codex, Cursor, Gemini CLI, Copilot and any
other client that implements the extension get the same hive skills from the
same server.

`initialize` and `server/discover` declare `resources` and
`extensions: {"io.modelcontextprotocol/skills": {}}`. Then:

| Method | Answer |
|--------|--------|
| `skills/list` | Pages of `Skill` entries (`cursor` in, `nextCursor` out, 50 per page, an entry never split): `uri` `skill://<name>/SKILL.md`, `frontmatter` verbatim, and `resources`: every file of the skill with `digest` (`sha256:<64 hex>` of its raw bytes) and `size` (bytes). |
| `skills/get` | `{uri}` of a SKILL.md: the same entry. A URI that names no served skill is `-32602`. |
| `resources/read` | Any `skill://` file a manifest lists: text when it is UTF-8, else a base64 `blob`; the bytes are the digested ones. Any other `skill://` URI is `-32602`. |

Results carry `resultType: "complete"`, `ttlMs: 0` and `cacheScope: "private"`.
A catalog that cannot be built answers `-32603`. `resources/directory/read`
(`directoryRead`) is not served: every manifest is complete, so a host has no
need for it.

Skills are deliberately not in `resources/list`. A client finds them through
`skills/list`, as the extension intends. `resources/list` stays the addon
resources (`workflow://`, `verb://`) under their own URI policy. A
`skill://` URI is still readable through `resources/read`.

**Files.** Only bytes inside the skill directory are served. Every directory
and file is resolved with all symlinks followed (`realpath` on cljw, whose
`getCanonicalPath` does not resolve them). Anything whose real path is not
inside the skill's real directory is left out and logged. That covers a link
to `/etc/passwd`, a link to a directory outside, and a loop such as `a -> .`.
A skill directory that resolves outside its root is skipped. The walk stops at
16 directory levels. File count and total size are checked from the listing
before any byte is read. The catalog keeps only digests and sizes: every
`resources/read` re-reads the file and sends it only if its size and digest
still match the manifest. A file edited since the catalog was built answers
`-32603` instead.

**Where skills come from.** A skill root is a directory of
`<name>/SKILL.md` skill directories.

| Source | Roots |
|--------|-------|
| `BB_MCP_SKILL_ROOTS` | `:`-separated directories. Set, it replaces the defaults; set and empty, no skill is served. |
| Default | The hive-mcp seed pack `<hive-mcp>/resources/hive-mcp/skills` and the hive-mcp-cli guides `<hive-mcp-cli>/internal/skill/guides`, each when it exists. The checkouts are `HIVE_MCP_DIR` and `HIVE_MCP_CLI_DIR`, else the siblings of the real bb-mcp checkout, found from the path of its own source file (not the working directory), with symlinks such as the `~/.local/share` anchor resolved. |
| Extensions | An init fn named in `BB_MCP_EXTENSIONS` calls `(bb-mcp.skills/register-root! ::id "/dir")`. |

Roots are read in that order, and the first root to serve a name keeps it. The
catalog is built on the first skills request and kept for the session.

**Validation.** Each skill is checked when it is loaded by
`propolis.skills.spec` (propolis, which follows the reference validator
`skills-ref validate`): `name` is 1-64 lowercase letters, digits and `-`, with
no leading, trailing or double hyphen, and equals its directory name;
`description` is 1-1024 characters; `compatibility`, if set, is 1-500
characters; `metadata` maps strings to strings. The limits SEP-2640 sets also
apply (`propolis.mcp.skills`): at most 512 files and 16 MiB per skill. A skill
that fails is skipped and the reason is logged on stderr (`bb-mcp: skill <dir>
skipped: ...`). Frontmatter fields outside the spec are an error in propolis,
but bb-mcp only logs them and serves them as written, because the extension
passes frontmatter through verbatim (`bb-mcp.skills/tolerated`). Hidden files,
and files whose names cannot be URI segments, are left out of the skill and
named in the log. The propolis conformance cases run in bb-mcp's tests on bb
and on cljw (`bb-mcp.skills-conformance-test`).

ClojureWasm has no YAML library, so frontmatter is read by propolis' strict
subset reader (`propolis.skills.frontmatter`): block mappings and sequences, flow
sequences of scalars, quoted and plain scalars, and block scalars. Anything
outside that subset is refused instead of guessed at. Anchors, tags, flow
mappings and an unquoted value containing `: ` are all refused. A host
re-parses `SKILL.md` with a full YAML parser and compares the result with the
entry, so a guessed reading would fail on the host anyway. SHA-256 is computed
in Clojure (`bb-mcp.skills.sha256`), because cljw has no `MessageDigest`.

### Caller identity

bb-mcp stamps every tool call it forwards to the hive with:

| Argument | Source |
|----------|--------|
| `_caller_id` | `coordinator:<instance>` for a coordinator session, `<slave-id>:<instance>` for a ling (`BB_MCP_AGENT_ID`, `BB_MCP_CLIENT_ID` or `CLAUDE_SWARM_SLAVE_ID`). Self-asserted; always overwrites a value the model put in the arguments. |
| `_caller_credential` | `HIVE_AGENT_CREDENTIAL`, the signed spawn credential the hive sets in the environment of a child it spawns. Opaque: bb-mcp never parses, logs or prints it. Present only when the variable is set and non-blank. A value the model put in the arguments is always dropped; the environment is the only source. |

Do not set `HIVE_AGENT_CREDENTIAL` by hand or in an MCP client config: the
hive mints it per spawn.

### Sixth-sense channel receptor

With channels on, bb-mcp polls hive-agent's sixth sense over the same nREPL
link and pushes each sense (a ling's ask, block, completion, truncation,
error...) to Claude Code as a `notifications/claude/channel` event. The
event's meta carries `agent`, `sense_class`, `project`, `parent`, `sense_id`
and, when the sense has them, `termination`, `error_type` and `reason`; the
content ends with the same detail compactly (`[termination=max-turns]`).

| Variable | Description | Default |
|----------|-------------|---------|
| `BB_MCP_CHANNELS` | `1` arms the receptor (opt-in) | off |
| `BB_MCP_SENSE_PARENT` | Parent whose lings this session hears; `*` or `all` hears every swarm on the host | This session's caller id, the parent hive-mcp records verbatim for lings it spawns (`coordinator:<instance>` for a coordinator, `<slave-id>:<instance>` for a ling); `CLAUDE_SWARM_SLAVE_ID` only when no caller id is known |
| `BB_MCP_SENSE_PROJECTS` | Comma list of project ids | all |
| `BB_MCP_SENSE_CLASSES` | Comma list of classes, e.g. `ask,blocked,completed,truncated,error` | all |
| `BB_MCP_SENSE_POLL_MS` | Poll interval | 1000 |
| `BB_MCP_SENSE_REPLAY` | `1` delivers the backlog from before the session | off |

When the hive has hive-agent's per-consumer port (`sense-port`), the drain
cursor is kept in the hive under its own consumer id, `<caller-id>#channel`,
apart from the session's manual `ss drain` calls (which default to the bare
caller id and would otherwise share one consume-once cursor), so a restarted
bb-mcp resumes where it left off; a consumer the hive has never seen starts
at the log head. On an older hive-agent it falls back to the stateless
`api/drain` with a cursor held in bb-mcp, dropping the first backlog and
re-reading from 0 whenever the hive's sense log restarts (epoch change or a
cursor that went backwards).

## Tools

bb-mcp serves two native tools and forwards everything else hive-mcp exposes.
hive-mcp's tools are consolidated, one tool per domain with a `command`
parameter, so the list is short: against hive-mcp on 2026-10-22, `tools/list`
returned 11.

### Native Tools (2)

Served by the head itself:

| Tool | Description |
|------|-------------|
| `bash` | Execute shell commands. Local on bb; on cljw it runs inside hive-mcp (cljw has no subprocess) |
| `clojure_eval` | Evaluate Clojure on an nREPL: hive-mcp's by default, or any `port` |

### hive-mcp Tools (dynamic)

Loaded from hive-mcp at startup. On 2026-10-22: `bb-mcp`, `code` (carto
navigation and structural editing, CIDER, analysis), `memory` (memory, the
knowledge graph, ingestion), `swarm` (lings, hivemind, sixth-sense), `project`
(kanban, workflows, transcripts), `git` (status, commits, ship), `fs`, `web`
and `multi` (batched calls). Each one lists its commands with `command='help'`.

### Dynamic Tool Loading

At startup, bb-mcp queries hive-mcp via nREPL for all available tools and creates forwarding handlers automatically. This ensures bb-mcp always has **automatic parity** with hive-mcp - no manual synchronization needed.

When hive-mcp adds new tools, bb-mcp picks them up automatically on next startup.

## Usage

### As MCP Server

MCP clients run `~/.local/share/hive-mcp/bb-mcp/start-bb-mcp.sh` (see
Installation). By hand, from the checkout:

```bash
# The launcher clients use (cljw, falling back to bb)
./start-bb-mcp.sh

# On cljw directly
cljw -cp src -m bb-mcp.core

# On bb
bb mcp            # or: bb -m bb-mcp.core
```

## Project Structure

```
bb-mcp/
├── bb-mcp                    # Entry: MCP server, or `bb-mcp setup`
├── start-bb-mcp.sh           # Launcher every MCP client runs (via the anchor)
├── bb.edn                    # Tasks: mcp, setup, test
├── src/bb_mcp/
│   ├── core.clj              # Main entry, MCP message loop
│   ├── protocol.clj          # JSON-RPC over stdio
│   ├── setup.clj             # `bb-mcp setup` pipeline (CLI)
│   ├── setup/                # model (pure plan), clients (registry), toml, io (boundary)
│   ├── host/                 # Runtime ports (bb, cljw)
│   ├── sense/                # Sixth-sense channel receptor
│   ├── wire/                 # bencode
│   └── tools/                # bash, nrepl client, hive (dynamic tools from hive-mcp)
└── test/                     # Tests (bb test)
```

All hive tools are loaded dynamically from hive-mcp at runtime, so there is
no static copy of them here.

## Development

```bash
# Run tests on babashka
bb test

# Run the same suites on cljw, one process per suite (or name some suites)
bb test:cljw
bb test:cljw bb-mcp.core-test

# Start an nREPL server for development
bb nrepl-server
```

### Adding New Tools

**Native tools** (no JVM needed):
1. Add to appropriate file in `src/bb_mcp/tools/` (bash, file, grep)
2. Register in `src/bb_mcp/core.clj` native-tools vector

**Emacs tools**: Add to hive-mcp instead - bb-mcp picks them up automatically via dynamic loading.

### nREPL Implementation

The nREPL client (`tools/nrepl.clj`) uses byte-based bencode for proper UTF-8 handling. Key functions:

- `eval-code` - Evaluate Clojure on remote nREPL
- `bencode-to-bytes` / `bdecode-from-stream` - Binary-safe bencode

## License

MIT
