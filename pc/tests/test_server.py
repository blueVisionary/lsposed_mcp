import asyncio

from lsposed_mcp import server


def test_phone_connection_lifetime_outlives_mcp_sessions(monkeypatch):
    calls = []

    class Coordinator:
        async def monitor(self):
            calls.append("monitor")
            await asyncio.Event().wait()

        async def close(self):
            calls.append("close")

    monkeypatch.setattr(server, "coordinator", Coordinator())

    async def exercise():
        app = server.create_app()
        async with app.router.lifespan_context(app):
            await asyncio.sleep(0)
            for _ in range(2):
                async with server.mcp._mcp_server.lifespan(server.mcp._mcp_server):
                    assert calls == ["monitor"]
                assert calls == ["monitor"]
        assert calls == ["monitor", "close"]

    asyncio.run(exercise())
