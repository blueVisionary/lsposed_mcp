import asyncio
from pathlib import Path

from lsposed_mcp.coordinator import Coordinator


class FakeAgent:
    def __init__(self, status: dict[str, object]) -> None:
        self.status = status
        self.writer = self

    def is_closing(self) -> bool:
        return False

    async def call(self, action: str, payload: dict[str, object], timeout: int = 5) -> dict[str, object]:
        assert action == "taskStatus"
        return self.status


def test_reconnect_reconciles_matching_task_and_reports_generation_drift(tmp_path: Path) -> None:
    coordinator = Coordinator(tmp_path / "state.db")
    coordinator.store.register_device("phone", "127.0.0.1", 1234, "adb", "00" * 32)
    lease = coordinator.store.reserve("phone", "session")
    task = coordinator.store.create_task("phone", "session", lease["token"],
                                         "example.app", 0, "example.app", [], 300)
    coordinator.clients["phone"] = FakeAgent({"state": "running", "generation": 1})

    assert asyncio.run(coordinator.reconcile("phone")) == []
    assert coordinator.store.task(task["task_id"])["state"] == "running"

    coordinator.clients["phone"] = FakeAgent({"state": "stopped", "generation": 2})
    differences = asyncio.run(coordinator.reconcile("phone"))
    assert differences[0]["error"] == "generation mismatch"
    assert coordinator.store.task(task["task_id"])["state"] == "running"
