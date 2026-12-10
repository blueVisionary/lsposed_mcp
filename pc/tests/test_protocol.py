import asyncio
import hashlib
import hmac
from pathlib import Path

from lsposed_mcp.coordinator import Coordinator
from lsposed_mcp.protocol import AgentClient, read_frame, write_frame


def test_authenticated_agent_round_trip_and_event_ack() -> None:
    async def scenario() -> None:
        device_id = "phone-test"
        secret = bytes.fromhex("ab" * 32)
        events = []

        async def handler(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
            hello = await read_frame(reader)
            expected = hmac.new(secret, f"client:{hello['nonce']}".encode(), hashlib.sha256).hexdigest()
            assert hello["clientProof"] == expected
            proof = hmac.new(secret, f"{device_id}:{hello['nonce']}".encode(), hashlib.sha256).hexdigest()
            await write_frame(writer, {"type": "hello", "deviceId": device_id, "proof": proof})
            request = await read_frame(reader)
            await write_frame(writer, {"type": "response", "id": request["id"],
                                       "ok": True, "result": {"ready": True}})
            await write_frame(writer, {"type": "event", "sequence": 1,
                                       "taskId": "task-1", "event": {"kind": "java_call"}})
            await asyncio.sleep(0.05)
            writer.close()
            await writer.wait_closed()

        server = await asyncio.start_server(handler, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]

        async def on_event(frame: dict) -> None:
            events.append(frame)

        client = AgentClient("127.0.0.1", port, device_id, secret, None, on_event)
        try:
            await client.connect()
            assert await client.call("probe", {}) == {"ready": True}
            await asyncio.sleep(0.05)
            assert events[0]["sequence"] == 1
        finally:
            await client.close()
            server.close()
            await server.wait_closed()

    asyncio.run(scenario())


def test_coordinator_persists_and_deduplicates_agent_events(tmp_path: Path) -> None:
    async def scenario() -> None:
        device_id = "phone-test"
        secret = bytes.fromhex("cd" * 32)
        acknowledgments = []

        async def handler(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
            hello = await read_frame(reader)
            proof = hmac.new(secret, f"{device_id}:{hello['nonce']}".encode(), hashlib.sha256).hexdigest()
            await write_frame(writer, {"type": "hello", "deviceId": device_id, "proof": proof})
            frame = {"type": "event", "sequence": 1, "taskId": "task-1", "event": {"kind": "jni_register"}}
            await write_frame(writer, frame)
            acknowledgments.append(await read_frame(reader))
            await write_frame(writer, frame)
            acknowledgments.append(await read_frame(reader))
            writer.close()
            await writer.wait_closed()

        server = await asyncio.start_server(handler, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]
        coordinator = Coordinator(tmp_path / "state.db")
        coordinator.store.register_device(device_id, "127.0.0.1", port, "adb", secret.hex())
        try:
            await coordinator.connect(device_id)
            await asyncio.sleep(0.05)
            assert [event["sequence"] for event in coordinator.store.events(device_id)] == [1]
            assert [item["sequence"] for item in acknowledgments] == [1, 1]
        finally:
            await coordinator.close()
            server.close()
            await server.wait_closed()

    asyncio.run(scenario())


def test_timeout_has_context_and_late_response_does_not_match_next_request() -> None:
    async def scenario() -> None:
        from lsposed_mcp.protocol import AgentError
        import pytest

        received = []

        async def handler(reader, writer):
            try:
                first = await read_frame(reader)
                received.append(first['action'])
                await asyncio.sleep(0.05)
                await write_frame(writer, {'type': 'response', 'id': first['id'],
                                          'ok': True, 'result': {'late': True}})
                second = await read_frame(reader)
                received.append(second['action'])
                await write_frame(writer, {'type': 'response', 'id': second['id'],
                                          'ok': True, 'result': {'state': 'running'}})
                await reader.read()
            finally:
                writer.close()
                await writer.wait_closed()

        server = await asyncio.start_server(handler, '127.0.0.1', 0)
        client = AgentClient('127.0.0.1', server.sockets[0].getsockname()[1],
                             'phone', b'', None, lambda frame: asyncio.sleep(0))
        client.reader, client.writer = await asyncio.open_connection(client.host, client.port)
        client.receiver = asyncio.create_task(client._receive())
        try:
            with pytest.raises(AgentError, match="startAnalysis.*timed out after 0.01s.*may still"):
                await client.call('startAnalysis', {}, timeout=0.01)
            assert not client.pending
            assert await client.call('taskStatus', {}, timeout=1) == {'state': 'running'}
            assert received == ['startAnalysis', 'taskStatus']
            assert not client.pending
        finally:
            await client.close()
            server.close()
            await server.wait_closed()

    asyncio.run(scenario())
