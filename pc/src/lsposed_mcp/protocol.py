"""Small framed protocol shared by the PC and phone agent."""

from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import secrets
import ssl
from collections.abc import Awaitable, Callable
from typing import Any


MAX_FRAME = 1024 * 1024


class AgentError(RuntimeError):
    pass


async def read_frame(reader: asyncio.StreamReader) -> dict[str, Any]:
    size = int.from_bytes(await reader.readexactly(4), "big")
    if size < 2 or size > MAX_FRAME:
        raise AgentError("invalid frame size")
    value = json.loads(await reader.readexactly(size))
    if not isinstance(value, dict):
        raise AgentError("frame must be an object")
    return value


async def write_frame(writer: asyncio.StreamWriter, value: dict[str, Any]) -> None:
    payload = json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode()
    if len(payload) > MAX_FRAME:
        raise AgentError("frame too large")
    writer.write(len(payload).to_bytes(4, "big") + payload)
    await writer.drain()


class AgentClient:
    def __init__(
        self,
        host: str,
        port: int,
        device_id: str,
        secret: bytes,
        tls: ssl.SSLContext | None,
        on_event: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        self.host = host
        self.port = port
        self.device_id = device_id
        self.secret = secret
        self.tls = tls
        self.on_event = on_event
        self.reader: asyncio.StreamReader | None = None
        self.writer: asyncio.StreamWriter | None = None
        self.pending: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self.receiver: asyncio.Task[None] | None = None

    async def connect(self) -> dict[str, Any]:
        self.reader, self.writer = await asyncio.wait_for(
            asyncio.open_connection(self.host, self.port, ssl=self.tls), timeout=5
        )
        nonce = secrets.token_hex(24)
        client_proof = hmac.new(self.secret, f"client:{nonce}".encode(), hashlib.sha256).hexdigest()
        await write_frame(
            self.writer,
            {"type": "hello", "version": 1, "nonce": nonce, "clientProof": client_proof},
        )
        answer = await asyncio.wait_for(read_frame(self.reader), timeout=5)
        expected = hmac.new(self.secret, f"{self.device_id}:{nonce}".encode(), hashlib.sha256).hexdigest()
        if (
            answer.get("type") != "hello"
            or answer.get("deviceId") != self.device_id
            or not hmac.compare_digest(str(answer.get("proof", "")), expected)
        ):
            await self.close()
            raise AgentError("agent identity verification failed")
        self.receiver = asyncio.create_task(self._receive())
        return answer

    async def _receive(self) -> None:
        assert self.reader is not None
        try:
            while True:
                frame = await read_frame(self.reader)
                if frame.get("type") == "event":
                    await self.on_event(frame)
                    continue
                request_id = frame.get("id")
                future = self.pending.pop(request_id, None)
                if future and not future.done():
                    future.set_result(frame)
        except Exception as error:
            for future in self.pending.values():
                if not future.done():
                    future.set_exception(AgentError(f"agent disconnected: {error}"))
            self.pending.clear()
            if self.writer:
                self.writer.close()

    async def call(self, action: str, payload: dict[str, Any], timeout: float = 15) -> dict[str, Any]:
        if self.writer is None or self.writer.is_closing():
            raise AgentError("agent is offline")
        request_id = secrets.token_hex(12)
        future: asyncio.Future[dict[str, Any]] = asyncio.get_running_loop().create_future()
        self.pending[request_id] = future
        try:
            await write_frame(
                self.writer,
                {"type": "request", "id": request_id, "action": action, "payload": payload},
            )
            try:
                response = await asyncio.wait_for(future, timeout)
            except asyncio.TimeoutError as error:
                raise AgentError(
                    f"agent action {action!r} timed out after {timeout:g}s; "
                    "the device may still be executing it. Check device/task status "
                    "before retrying; the request was not automatically retried."
                ) from error
            if response.get("type") != "response" or not response.get("ok"):
                raise AgentError(str(response.get("error", "agent rejected request")))
            result = response.get("result", {})
            if not isinstance(result, dict):
                raise AgentError("invalid agent response")
            return result
        finally:
            self.pending.pop(request_id, None)

    async def close(self) -> None:
        if self.receiver:
            self.receiver.cancel()
        if self.writer:
            self.writer.close()
            await self.writer.wait_closed()
        self.writer = None
