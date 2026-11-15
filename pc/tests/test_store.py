from pathlib import Path

import pytest

from lsposed_mcp.store import StateError, Store


@pytest.fixture
def store(tmp_path: Path) -> Store:
    result = Store(tmp_path / "state.db")
    result.register_device("phone-1", "127.0.0.1", 12345, "adb", "00" * 32)
    return result


def test_reservation_is_exclusive_even_when_idle(store: Store) -> None:
    lease = store.reserve("phone-1", "session-a")
    with pytest.raises(StateError, match="reserved"):
        store.reserve("phone-1", "session-b")
    assert store.reserve("phone-1", "session-a")["token"] == lease["token"]
    store.release("phone-1", "session-a", lease["token"])
    new_lease = store.reserve("phone-1", "session-b")
    assert new_lease["fence"] > lease["fence"]
    with pytest.raises(StateError, match="invalid"):
        store.require_lease("phone-1", "session-a", lease["token"])


def test_tasks_are_independent_and_updates_require_generation(store: Store) -> None:
    lease = store.reserve("phone-1", "session-a")
    first = store.create_task("phone-1", "session-a", lease["token"], "app.one", 0, "app.one", [], 300)
    second = store.create_task("phone-1", "session-a", lease["token"], "app.two", 0, "app.two", [], 300)
    updated = store.update_task(first["task_id"], 1, [{"ruleId": "rule-1"}])
    assert updated["generation"] == 2
    assert store.task(second["task_id"])["generation"] == 1
    with pytest.raises(StateError, match="stale"):
        store.update_task(first["task_id"], 1, [])
    with pytest.raises(StateError, match="active tasks"):
        store.release("phone-1", "session-a", lease["token"])


def test_events_are_deduplicated_and_paginated(store: Store) -> None:
    store.add_event("phone-1", 1, "task", {"value": "first"})
    store.add_event("phone-1", 1, "task", {"value": "duplicate"})
    store.add_event("phone-1", 2, "task", {"value": "second"})
    assert [event["event"]["value"] for event in store.events("phone-1", limit=1)] == ["first"]
    assert [event["sequence"] for event in store.events("phone-1", after=1)] == [2]
