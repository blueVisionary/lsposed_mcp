"""Long-lived MCP tool server and device connector."""

from __future__ import annotations

import asyncio
import os
import secrets
import ssl
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

from mcp.server.fastmcp import FastMCP
import uvicorn

from .coordinator import Coordinator


def _tls_context() -> ssl.SSLContext | None:
    certificate = os.environ.get("LSPOSED_CA_CERT")
    if not certificate:
        return None
    context = ssl.create_default_context(cafile=certificate)
    context.check_hostname = False
    client_cert = os.environ.get("LSPOSED_CLIENT_CERT")
    client_key = os.environ.get("LSPOSED_CLIENT_KEY")
    if client_cert and client_key:
        context.load_cert_chain(client_cert, client_key)
    return context


database = Path(os.environ.get("LSPOSED_STATE_DB", str(Path.home() / ".local/share/lsposed-mcp/state.db")))
coordinator = Coordinator(database, _tls_context())


@asynccontextmanager
async def lifespan(_app):
    monitor = asyncio.create_task(coordinator.monitor())
    try:
        yield
    finally:
        monitor.cancel()
        try:
            await monitor
        except asyncio.CancelledError:
            pass
        await coordinator.close()


mcp = FastMCP(
    "LSPosed MCP",
    host=os.environ.get("LSPOSED_MCP_HOST", "127.0.0.1"),
    port=int(os.environ.get("LSPOSED_MCP_PORT", "8000")),
    stateless_http=False,
)


@mcp.tool()
def list_devices() -> list[dict[str, Any]]:
    """List known phones, connection status and exclusive reservations."""
    return coordinator.list_devices()


@mcp.tool()
async def connect_adb(serial: str) -> dict[str, Any]:
    """Discover the root Agent through a connected ADB device and open a forwarded channel."""
    return await coordinator.connect_adb(serial)


@mcp.tool()
async def connect_network(device_id: str, host: str, port: int) -> dict[str, Any]:
    """Connect a previously paired phone over its TLS network endpoint."""
    known = coordinator.store.device(device_id)
    coordinator.store.register_device(device_id, host, port, "tls", known["secret"])
    return await coordinator.connect(device_id)


@mcp.tool()
async def probe_device(device_id: str) -> dict[str, Any]:
    """Run Agent, Vector, module and kernel maps-filter readiness checks before analysis."""
    return await coordinator.probe(device_id)


@mcp.tool()
async def reserve_device(device_id: str | None = None, ttl_seconds: int = 300) -> dict[str, Any]:
    """Reserve an idle phone; a reservation remains exclusive between tasks."""
    if device_id is None:
        candidates = [device for device in coordinator.list_devices()
                      if device["connected"] and (device["session_id"] is None or device["expires"] <= time.time())]
        if not candidates:
            raise RuntimeError("no idle phone is connected")
        device_id = candidates[0]["device_id"]
    session_id = secrets.token_hex(16)
    return await coordinator.reserve(device_id, session_id, ttl_seconds)


@mcp.tool()
async def renew_device(device_id: str, session_id: str, lease_token: str,
                       ttl_seconds: int = 300) -> dict[str, Any]:
    """Renew the same session's exclusive reservation."""
    coordinator.store.require_lease(device_id, session_id, lease_token)
    return await coordinator.reserve(device_id, session_id, ttl_seconds)


@mcp.tool()
async def release_device(device_id: str, session_id: str, lease_token: str) -> dict[str, str]:
    """Release a reservation after all its analysis tasks have stopped."""
    await coordinator.release(device_id, session_id, lease_token)
    return {"state": "released"}


@mcp.tool()
async def inspect_target(device_id: str, package_name: str, user_id: int = 0) -> dict[str, Any]:
    """Inspect an installed package and its processes before writing analysis rules."""
    return await coordinator._client(device_id).call(
        "inspectTarget", {"packageName": package_name, "userId": user_id}
    )


@mcp.tool()
async def create_analysis(device_id: str, session_id: str, lease_token: str,
                          package_name: str, rules: list[dict[str, Any]],
                          user_id: int = 0, process_name: str = "",
                          ttl_seconds: int = 1800) -> dict[str, Any]:
    """Create a task and durably commit its first complete rule set to the phone."""
    return await coordinator.create_task(device_id, session_id, lease_token,
                                         package_name, user_id, process_name, rules, ttl_seconds)


@mcp.tool()
async def apply_rules(task_id: str, session_id: str, lease_token: str,
                      base_generation: int, rules: list[dict[str, Any]]) -> dict[str, Any]:
    """Atomically replace one task's rules using its current generation."""
    return await coordinator.replace_rules(task_id, session_id, lease_token,
                                           base_generation, rules)


@mcp.tool()
async def start_analysis(task_id: str, session_id: str, lease_token: str) -> dict[str, Any]:
    """Prepare Vector scope, cold-start the target and confirm Hook installation."""
    return await coordinator.start_task(task_id, session_id, lease_token)


@mcp.tool()
async def stop_analysis(task_id: str, session_id: str, lease_token: str) -> dict[str, Any]:
    """Revoke one task's rules; report stopping until all live processes confirm."""
    return await coordinator.stop_task(task_id, session_id, lease_token)


@mcp.tool()
async def get_hook_status(task_id: str, session_id: str, lease_token: str) -> dict[str, Any]:
    """Read task and per-rule state from the PC and phone."""
    task = coordinator.store.task(task_id)
    coordinator.store.require_lease(task["device_id"], session_id, lease_token)
    return await coordinator.task_status(task_id)


@mcp.tool()
def query_events(device_id: str, session_id: str, lease_token: str,
                 after_sequence: int = 0, limit: int = 100) -> list[dict[str, Any]]:
    """Read one bounded page of captured events in device sequence order."""
    coordinator.store.require_lease(device_id, session_id, lease_token)
    return coordinator.store.events(device_id, after_sequence, limit)


@mcp.tool()
async def stream_events(device_id: str, session_id: str, lease_token: str,
                        after_sequence: int = 0, timeout_seconds: int = 10,
                        limit: int = 100) -> list[dict[str, Any]]:
    """Wait briefly for events and return a bounded page; call again with the last sequence."""
    coordinator.store.require_lease(device_id, session_id, lease_token)
    end = asyncio.get_running_loop().time() + min(max(timeout_seconds, 0), 30)
    while True:
        events = coordinator.store.events(device_id, after_sequence, limit)
        if events or asyncio.get_running_loop().time() >= end:
            return events
        await asyncio.sleep(0.2)


@mcp.tool()
def list_jni_registrations(device_id: str, session_id: str, lease_token: str,
                           after_sequence: int = 0, limit: int = 100) -> dict[str, Any]:
    """List captured RegisterNatives mappings and their so-relative offsets."""
    coordinator.store.require_lease(device_id, session_id, lease_token)
    page = coordinator.store.events(device_id, after_sequence, limit)
    return {"events": [item for item in page if item["event"].get("kind") == "jni_register"],
            "nextSequence": page[-1]["sequence"] if page else after_sequence}


def create_app():
    app = mcp.streamable_http_app()
    transport_lifespan = app.router.lifespan_context

    @asynccontextmanager
    async def app_lifespan(application):
        async with lifespan(application):
            async with transport_lifespan(application):
                yield

    app.router.lifespan_context = app_lifespan
    return app


def main() -> None:
    uvicorn.run(create_app(), host=mcp.settings.host, port=mcp.settings.port)


if __name__ == "__main__":
    main()
