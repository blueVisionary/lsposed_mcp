"""One long-lived coordinator owns all device connections and leases."""

from __future__ import annotations

import asyncio
import json
import ssl
import subprocess
import time
from pathlib import Path
from typing import Any

from .protocol import AgentClient, AgentError, write_frame
from .rules import validate_rules
from .store import StateError, Store


class Coordinator:
    def __init__(self, database: Path, tls_context: ssl.SSLContext | None = None) -> None:
        self.store = Store(database)
        self.tls_context = tls_context
        self.clients: dict[str, AgentClient] = {}
        self.locks: dict[str, asyncio.Lock] = {}
        self.adb_serials: dict[str, str] = {}
        self.retry_after: dict[str, float] = {}

    async def connect(self, device_id: str) -> dict[str, Any]:
        device = self.store.device(device_id)
        if device["transport"] == "tls" and self.tls_context is None:
            raise AgentError("TLS credentials are required for network devices")
        previous = self.clients.pop(device_id, None)
        if previous:
            await previous.close()

        async def receive_event(frame: dict[str, Any]) -> None:
            sequence = frame.get("sequence")
            task_id = frame.get("taskId")
            event = frame.get("event")
            if not isinstance(sequence, int) or sequence < 1 or not isinstance(task_id, str) or not isinstance(event, dict):
                raise AgentError("invalid event")
            self.store.add_event(device_id, sequence, task_id, event)
            if client.writer:
                await write_frame(client.writer, {"type": "eventAck", "sequence": sequence})

        client = AgentClient(
            device["host"], device["port"], device_id,
            bytes.fromhex(device["secret"]),
            self.tls_context if device["transport"] == "tls" else None,
            receive_event,
        )
        hello = await client.connect()
        self.clients[device_id] = client
        self.store.seen(device_id)
        hello["reconciliation"] = await self.reconcile(device_id)
        return hello

    async def reconcile(self, device_id: str) -> list[dict[str, Any]]:
        """Refresh task states after a phone reconnect without hiding generation drift."""
        differences: list[dict[str, Any]] = []
        for task in self.store.active_tasks(device_id):
            try:
                remote = await self._client(device_id).call(
                    "taskStatus", {"taskId": task["task_id"]}, timeout=5
                )
            except AgentError as error:
                differences.append({"taskId": task["task_id"], "error": str(error)})
                continue
            if remote.get("generation") != task["generation"]:
                differences.append({"taskId": task["task_id"], "error": "generation mismatch",
                                    "pcGeneration": task["generation"],
                                    "agentGeneration": remote.get("generation")})
                continue
            state = remote.get("state")
            if state in {"partial", "restart_required", "pending_load"}:
                differences.append({"taskId": task["task_id"], "state": state,
                                    "processes": remote.get("processes", [])})
                continue
            if state in {"committed", "preparing", "running", "stopping", "stopped", "failed"}:
                self.store.set_task_state(task["task_id"], state)
            else:
                differences.append({"taskId": task["task_id"], "error": "invalid agent state"})
        return differences

    async def connect_adb(self, serial: str) -> dict[str, Any]:
        if not serial:
            raise StateError("ADB serial is required")
        identity_result = await asyncio.to_thread(
            subprocess.run,
            ["adb", "-s", serial, "shell", "su", "-c",
             "cat /data/adb/runtime_analysis_service/identity.json"],
            capture_output=True, text=True, timeout=10,
        )
        if identity_result.returncode != 0:
            raise AgentError("Agent identity unavailable through ADB")
        identity = json.loads(identity_result.stdout)
        device_id = identity["deviceId"]
        secret = identity["secret"]
        result = await asyncio.to_thread(
            subprocess.run,
            ["adb", "-s", serial, "forward", "tcp:0", "localabstract:runtime_agent_ipc"],
            capture_output=True, text=True, timeout=10,
        )
        if result.returncode != 0:
            raise AgentError(result.stderr.strip() or "ADB forwarding failed")
        port = int(result.stdout.strip())
        self.store.register_device(device_id, "127.0.0.1", port, "adb", secret)
        self.adb_serials[serial] = device_id
        return await self.connect(device_id)

    async def monitor(self) -> None:
        while True:
            try:
                result = await asyncio.to_thread(
                    subprocess.run, ["adb", "devices"], capture_output=True,
                    text=True, timeout=5,
                )
                if result.returncode == 0:
                    for line in result.stdout.splitlines()[1:]:
                        fields = line.split()
                        if len(fields) < 2 or fields[1] != "device":
                            continue
                        serial = fields[0]
                        device_id = self.adb_serials.get(serial)
                        if device_id and self._connected(device_id):
                            continue
                        if self.retry_after.get(serial, 0) > time.monotonic():
                            continue
                        try:
                            await self.connect_adb(serial)
                        except Exception:
                            self.retry_after[serial] = time.monotonic() + 30
                for device in self.store.devices():
                    device_id = device["device_id"]
                    if device["transport"] != "tls" or self._connected(device_id):
                        continue
                    if self.retry_after.get(device_id, 0) > time.monotonic():
                        continue
                    try:
                        await self.connect(device_id)
                    except Exception:
                        self.retry_after[device_id] = time.monotonic() + 30
            except (FileNotFoundError, subprocess.TimeoutExpired):
                pass
            await asyncio.sleep(5)

    def _connected(self, device_id: str) -> bool:
        client = self.clients.get(device_id)
        return bool(client and client.writer and not client.writer.is_closing())

    def list_devices(self) -> list[dict[str, Any]]:
        result = self.store.devices()
        for device in result:
            device["connected"] = self._connected(device["device_id"])
        return result

    def _client(self, device_id: str) -> AgentClient:
        client = self.clients.get(device_id)
        if not client or not client.writer or client.writer.is_closing():
            raise AgentError("device unreachable; Agent state unknown")
        return client

    async def probe(self, device_id: str) -> dict[str, Any]:
        # End-to-end canary includes package/scope commands, app startup and
        # restoration. It routinely exceeds the ordinary RPC budget (15s).
        return await self._client(device_id).call("probe", {}, timeout=120)

    async def reserve(self, device_id: str, session_id: str, ttl: int = 300) -> dict[str, Any]:
        self._client(device_id)
        lease = self.store.reserve(device_id, session_id, ttl)
        try:
            await self._client(device_id).call("setLease", lease)
        except Exception:
            self.store.release(device_id, session_id, lease["token"])
            raise
        return lease

    async def release(self, device_id: str, session_id: str, token: str) -> None:
        self.store.require_lease(device_id, session_id, token)
        self.store.ensure_releaseable(device_id)
        await self._client(device_id).call("clearLease", {"leaseToken": token})
        self.store.release(device_id, session_id, token)

    async def create_task(self, device_id: str, session_id: str, token: str,
                          package_name: str, user_id: int, process_name: str,
                          rules: list[dict[str, Any]], ttl: int = 1800) -> dict[str, Any]:
        validate_rules(rules)
        self._client(device_id)
        task = self.store.create_task(device_id, session_id, token, package_name,
                                      user_id, process_name, rules, ttl)
        try:
            await self._client(device_id).call("applyRules", task | {"leaseToken": token})
            self.store.set_task_state(task["task_id"], "committed")
        except Exception:
            self.store.set_task_state(task["task_id"], "failed")
            raise
        return self.store.task(task["task_id"])

    async def replace_rules(self, task_id: str, session_id: str, token: str,
                            base_generation: int, rules: list[dict[str, Any]]) -> dict[str, Any]:
        validate_rules(rules)
        lock = self.locks.setdefault(task_id, asyncio.Lock())
        async with lock:
            task = self.store.task(task_id)
            self.store.require_lease(task["device_id"], session_id, token)
            if task["generation"] != base_generation:
                raise StateError("stale rule generation")
            await self._client(task["device_id"]).call(
                "applyRules", task | {"generation": base_generation + 1,
                                       "rules": rules, "leaseToken": token}
            )
            return self.store.update_task(task_id, base_generation, rules)

    async def start_task(self, task_id: str, session_id: str, token: str) -> dict[str, Any]:
        task = self.store.task(task_id)
        self.store.require_lease(task["device_id"], session_id, token)
        preflight = await self.probe(task["device_id"])
        if not preflight.get("ready"):
            raise AgentError(f"preflight failed: {preflight}")
        self.store.set_task_state(task_id, "preparing")
        result = await self._client(task["device_id"]).call(
            "startAnalysis", {"taskId": task_id, "leaseToken": token}, timeout=30
        )
        if result.get("state") == "preparing":
            for _ in range(50):
                await asyncio.sleep(0.2)
                status = await self._client(task["device_id"]).call(
                    "taskStatus", {"taskId": task_id}
                )
                if status.get("state") in {"running", "failed", "stopped", "partial", "restart_required"}:
                    result = status
                    break
        if result.get("state") in {"running", "failed"}:
            self.store.set_task_state(task_id, result["state"])
        return result

    async def stop_task(self, task_id: str, session_id: str, token: str) -> dict[str, Any]:
        task = self.store.task(task_id)
        self.store.require_lease(task["device_id"], session_id, token)
        self.store.set_task_state(task_id, "stopping")
        result = await self._client(task["device_id"]).call(
            "stopAnalysis", {"taskId": task_id, "leaseToken": token}, timeout=30
        )
        if result.get("state") == "stopped":
            self.store.set_task_state(task_id, "stopped")
        return result

    async def task_status(self, task_id: str) -> dict[str, Any]:
        task = self.store.task(task_id)
        remote = await self._client(task["device_id"]).call("taskStatus", {"taskId": task_id})
        return task | {"agent": remote}

    async def close(self) -> None:
        for client in self.clients.values():
            await client.close()
        self.clients.clear()
