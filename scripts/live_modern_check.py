"""Drive this checkout's bb-mcp with the official MCP Python SDK client.

Run through scripts/live-modern-check.sh, which provides the SDK.

Usage: live_modern_check.py <start-bb-mcp.sh> <log-dir>

The client connects in its default mode, 'auto': it probes server/discover
at the newest revision it knows and falls back to initialize only when the
server is not a modern one. The wire is recorded in <log-dir>/live-in.jsonl
(client to server) and <log-dir>/live-out.jsonl (server to client).

Exit status: 0 when the server answered in a per-request revision and every
step succeeded, 1 otherwise.
"""

import asyncio
import os
import sys

from mcp import Client
from mcp.client.stdio import StdioServerParameters

HANDSHAKE_REVISIONS = {"2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"}


async def check(start: str, logs: str) -> bool:
    env = dict(os.environ)
    env["BB_MCP_NO_UPDATE_CHECK"] = "1"
    env["BB_MCP_PROJECT_DIR"] = logs
    wire = f'tee "{logs}/live-in.jsonl" | "{start}" | tee "{logs}/live-out.jsonl"'
    params = StdioServerParameters(command="bash", args=["-c", wire], env=env)
    async with Client(params, read_timeout_seconds=90) as client:
        revision = client.protocol_version
        print("revision:", revision)
        print("server:", client.server_info.name, client.server_info.version)
        tools = await client.list_tools()
        print("tools:", len(tools.tools))
        result = await client.call_tool("bash", {"command": "echo live-modern-check"})
        text = "".join(c.text for c in result.content if hasattr(c, "text"))
        print("bash call:", "error" if result.is_error else "ok", repr(text[:60]))
        resources = await client.list_resources()
        print("resources:", len(resources.resources))
        async with client.listen(tools_list_changed=True) as subscription:
            print("listen acknowledged, granted:", subscription.honored)
        return (
            revision not in HANDSHAKE_REVISIONS
            and len(tools.tools) > 0
            and not result.is_error
            and "live-modern-check" in text
        )


if __name__ == "__main__":
    sys.exit(0 if asyncio.run(check(sys.argv[1], sys.argv[2])) else 1)
