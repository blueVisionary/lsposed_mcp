"""SQLite state shared by all MCP requests in the coordinator process."""

from __future__ import annotations

import json
import os
import secrets
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any


class StateError(RuntimeError):
    pass


class Store:
    def __init__(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        self.db = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        os.chmod(path, 0o600)
        self.db.row_factory = sqlite3.Row
        self.lock = threading.RLock()
        self.db.executescript(
            """
            PRAGMA journal_mode=WAL;
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                host TEXT NOT NULL,
                port INTEGER NOT NULL,
                transport TEXT NOT NULL,
                secret TEXT NOT NULL,
                last_seen REAL,
                fence INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS leases (
                device_id TEXT PRIMARY KEY REFERENCES devices(device_id),
                session_id TEXT NOT NULL,
                token TEXT NOT NULL,
                fence INTEGER NOT NULL,
                expires REAL NOT NULL
            );
            CREATE TABLE IF NOT EXISTS tasks (
                task_id TEXT PRIMARY KEY,
                device_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                package_name TEXT NOT NULL,
                user_id INTEGER NOT NULL,
                process_name TEXT NOT NULL,
                generation INTEGER NOT NULL,
                rules_json TEXT NOT NULL,
                state TEXT NOT NULL,
                expires REAL NOT NULL
            );
            CREATE TABLE IF NOT EXISTS events (
                device_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                task_id TEXT NOT NULL,
                event_json TEXT NOT NULL,
                PRIMARY KEY (device_id, sequence)
            );
            """
        )

    def register_device(self, device_id: str, host: str, port: int, transport: str, secret: str) -> None:
        if not device_id or not secret or transport not in {"adb", "tls"}:
            raise StateError("invalid device registration")
        with self.lock:
            self.db.execute(
                """INSERT INTO devices(device_id,host,port,transport,secret)
                   VALUES(?,?,?,?,?) ON CONFLICT(device_id) DO UPDATE SET
                   host=excluded.host, port=excluded.port, transport=excluded.transport,
                   secret=excluded.secret""",
                (device_id, host, port, transport, secret),
            )

    def device(self, device_id: str) -> dict[str, Any]:
        row = self.db.execute("SELECT * FROM devices WHERE device_id=?", (device_id,)).fetchone()
        if row is None:
            raise StateError("unknown device")
        return dict(row)

    def devices(self) -> list[dict[str, Any]]:
        with self.lock:
            rows = self.db.execute(
                """SELECT d.device_id,d.host,d.port,d.transport,d.last_seen,
                          l.session_id,l.expires FROM devices d
                   LEFT JOIN leases l ON l.device_id=d.device_id ORDER BY d.device_id"""
            ).fetchall()
            return [dict(row) for row in rows]

    def seen(self, device_id: str) -> None:
        with self.lock:
            self.db.execute("UPDATE devices SET last_seen=? WHERE device_id=?", (time.time(), device_id))

    def reserve(self, device_id: str, session_id: str, ttl: int = 300) -> dict[str, Any]:
        if not session_id or ttl < 30 or ttl > 3600:
            raise StateError("invalid session or lease duration")
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                device = self.db.execute(
                    "SELECT fence FROM devices WHERE device_id=?", (device_id,)
                ).fetchone()
                if device is None:
                    raise StateError("unknown device")
                current = self.db.execute(
                    "SELECT * FROM leases WHERE device_id=?", (device_id,)
                ).fetchone()
                now = time.time()
                if current and current["expires"] > now:
                    if current["session_id"] != session_id:
                        raise StateError("device is reserved by another session")
                    self.db.execute(
                        "UPDATE leases SET expires=? WHERE device_id=?", (now + ttl, device_id)
                    )
                    result = dict(current) | {"expires": now + ttl}
                else:
                    active = self.db.execute(
                        """SELECT 1 FROM tasks WHERE device_id=?
                           AND state NOT IN ('stopped','failed') LIMIT 1""",
                        (device_id,),
                    ).fetchone()
                    if active:
                        raise StateError("old tasks require reconciliation before reservation")
                    fence = device["fence"] + 1
                    token = secrets.token_hex(24)
                    self.db.execute(
                        "UPDATE devices SET fence=? WHERE device_id=?", (fence, device_id)
                    )
                    self.db.execute(
                        """INSERT INTO leases(device_id,session_id,token,fence,expires)
                           VALUES(?,?,?,?,?) ON CONFLICT(device_id) DO UPDATE SET
                           session_id=excluded.session_id, token=excluded.token,
                           fence=excluded.fence, expires=excluded.expires""",
                        (device_id, session_id, token, fence, now + ttl),
                    )
                    result = dict(device_id=device_id, session_id=session_id, token=token,
                                  fence=fence, expires=now + ttl)
                self.db.execute("COMMIT")
                return result
            except BaseException:
                self.db.execute("ROLLBACK")
                raise

    def require_lease(self, device_id: str, session_id: str, token: str) -> dict[str, Any]:
        with self.lock:
            row = self.db.execute("SELECT * FROM leases WHERE device_id=?", (device_id,)).fetchone()
            if not row or row["session_id"] != session_id or row["token"] != token:
                raise StateError("invalid device lease")
            if row["expires"] <= time.time():
                raise StateError("device lease expired")
            return dict(row)

    def release(self, device_id: str, session_id: str, token: str) -> None:
        self.require_lease(device_id, session_id, token)
        self.ensure_releaseable(device_id)
        with self.lock:
            self.db.execute("DELETE FROM leases WHERE device_id=?", (device_id,))

    def ensure_releaseable(self, device_id: str) -> None:
        with self.lock:
            active = self.db.execute(
                "SELECT 1 FROM tasks WHERE device_id=? AND state NOT IN ('stopped','failed') LIMIT 1",
                (device_id,),
            ).fetchone()
            if active:
                raise StateError("stop active tasks before releasing device")

    def create_task(self, device_id: str, session_id: str, token: str,
                    package_name: str, user_id: int, process_name: str,
                    rules: list[dict[str, Any]], ttl: int) -> dict[str, Any]:
        self.require_lease(device_id, session_id, token)
        if not package_name or user_id < 0 or ttl < 30:
            raise StateError("invalid analysis target")
        task_id = secrets.token_hex(16)
        task = dict(task_id=task_id, device_id=device_id, session_id=session_id,
                    package_name=package_name, user_id=user_id,
                    process_name=process_name or package_name, generation=1,
                    rules=rules, state="created", expires=time.time() + ttl)
        with self.lock:
            self.db.execute(
                "INSERT INTO tasks VALUES(?,?,?,?,?,?,?,?,?,?)",
                (task_id, device_id, session_id, package_name, user_id,
                 task["process_name"], 1, json.dumps(rules), "created", task["expires"]),
            )
        return task

    def task(self, task_id: str) -> dict[str, Any]:
        with self.lock:
            row = self.db.execute("SELECT * FROM tasks WHERE task_id=?", (task_id,)).fetchone()
        if row is None:
            raise StateError("unknown task")
        result = dict(row)
        result["rules"] = json.loads(result.pop("rules_json"))
        return result

    def active_tasks(self, device_id: str) -> list[dict[str, Any]]:
        with self.lock:
            rows = self.db.execute(
                """SELECT task_id FROM tasks WHERE device_id=?
                   AND state NOT IN ('stopped','failed') ORDER BY task_id""",
                (device_id,),
            ).fetchall()
        return [self.task(row["task_id"]) for row in rows]

    def update_task(self, task_id: str, base_generation: int, rules: list[dict[str, Any]]) -> dict[str, Any]:
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                row = self.db.execute("SELECT generation,state FROM tasks WHERE task_id=?", (task_id,)).fetchone()
                if not row or row["generation"] != base_generation or row["state"] in {"stopped", "failed"}:
                    raise StateError("stale or inactive task")
                self.db.execute(
                    "UPDATE tasks SET generation=?,rules_json=?,state='committed' WHERE task_id=?",
                    (base_generation + 1, json.dumps(rules), task_id),
                )
                self.db.execute("COMMIT")
            except BaseException:
                self.db.execute("ROLLBACK")
                raise
        return self.task(task_id)

    def set_task_state(self, task_id: str, state: str) -> None:
        if state not in {"created", "committed", "preparing", "running", "stopping", "stopped", "failed"}:
            raise StateError("invalid task state")
        with self.lock:
            self.db.execute("UPDATE tasks SET state=? WHERE task_id=?", (state, task_id))

    def add_event(self, device_id: str, sequence: int, task_id: str, event: dict[str, Any]) -> None:
        with self.lock:
            self.db.execute(
                "INSERT OR IGNORE INTO events VALUES(?,?,?,?)",
                (device_id, sequence, task_id, json.dumps(event)),
            )

    def events(self, device_id: str, after: int = 0, limit: int = 100) -> list[dict[str, Any]]:
        with self.lock:
            rows = self.db.execute(
                """SELECT sequence,task_id,event_json FROM events
                   WHERE device_id=? AND sequence>? ORDER BY sequence LIMIT ?""",
                (device_id, after, min(max(limit, 1), 1000)),
            ).fetchall()
        return [dict(sequence=row["sequence"], task_id=row["task_id"],
                     event=json.loads(row["event_json"])) for row in rows]
