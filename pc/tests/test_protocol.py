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
