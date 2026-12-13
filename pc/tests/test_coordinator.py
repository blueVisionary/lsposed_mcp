import asyncio
from pathlib import Path
import pytest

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


@pytest.mark.parametrize("state", ["partial", "restart_required", "pending_load"])
def test_reconnect_reports_process_diagnostics_without_claiming_stopped(tmp_path: Path, state: str) -> None:
    coordinator = Coordinator(tmp_path / "state.db")
    coordinator.store.register_device("phone", "127.0.0.1", 1234, "adb", "00" * 32)
    lease = coordinator.store.reserve("phone", "session")
    task = coordinator.store.create_task("phone", "session", lease["token"],
                                         "example.app", 0, "example.app", [], 300)
    coordinator.store.set_task_state(task["task_id"], "running")
    processes = [{"pid": 123, "state": state, "reason": "capture diagnostic"}]
    coordinator.clients["phone"] = FakeAgent({"state": state, "generation": 1, "processes": processes})

    differences = asyncio.run(coordinator.reconcile("phone"))

    assert differences == [{"taskId": task["task_id"], "state": state, "processes": processes}]
    assert coordinator.store.task(task["task_id"])["state"] == "running"


def test_probe_uses_canary_budget(tmp_path: Path) -> None:
    class CanaryAgent:
        async def call(self, action, payload, timeout=15):
            assert action == 'probe'
            assert payload == {}
            assert timeout == 120
            return {'ready': True, 'endToEndVerified': True}

        def is_closing(self):
            return False

        @property
        def writer(self):
            return self

    coordinator = Coordinator(tmp_path / 'state.db')
    coordinator.clients['phone'] = CanaryAgent()
    assert asyncio.run(coordinator.probe('phone'))['endToEndVerified']


def test_probe_exposes_kernel_maps_filter_status(tmp_path: Path) -> None:
    class KernelMapsAgent:
        async def call(self, action, payload, timeout=15):
            assert action == 'probe'
            return {
                'ready': True,
                'endToEndVerified': True,
                'rootImplementation': 'apatch',
                'kpmInstalled': False,
                'kernelMapsFilter': 'unavailable',
            }

        @property
        def writer(self):
            return self

        def is_closing(self):
            return False

    coordinator = Coordinator(tmp_path / 'state.db')
    coordinator.clients['phone'] = KernelMapsAgent()
    result = asyncio.run(coordinator.probe('phone'))
    assert result['ready'] is True
    assert result['kpmInstalled'] is False
    assert result['kernelMapsFilter'] == 'unavailable'
