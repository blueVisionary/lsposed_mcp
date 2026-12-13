"""Install vector-maps.kpm into APatch's boot-loaded KPM directory over ADB."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tempfile
import time
from typing import Any
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_KPM = ROOT / "Vector/kpm/build/vector-maps.kpm"
KPM_NAME = "vector-module-maps"
KPM_INFO_MARKER = b"name=vector-module-maps\x00"
DEVICE_KPM_DIR = f"/data/adb/ap/kpm/{KPM_NAME}"
DEVICE_KPM_PATH = f"{DEVICE_KPM_DIR}/{KPM_NAME}.kpm"
VECTOR_KPMCTL = "/data/adb/modules/rtvector/bin/arm64-v8a/vector-kpmctl"
SUPPORTED_KERNELS = frozenset({(5, 15, 167), (5, 10, 236)})
SUPPORTED_ABI = "arm64-v8a"
SELINUX_CONTEXT = "u:object_r:adb_data_file:s0"
BOOT_TIMEOUT_SECONDS = 150


class DeployError(RuntimeError):
    pass


def parse_kernel_version(release: str) -> tuple[int, int, int] | None:
    match = re.match(r"^\s*(\d+)\.(\d+)\.(\d+)", release)
    if not match:
        return None
    return tuple(int(part) for part in match.groups())


def require_supported_kernel(release: str) -> None:
    version = parse_kernel_version(release)
    if version not in SUPPORTED_KERNELS:
        expected = " or ".join(
            ".".join(str(part) for part in kernel) for kernel in sorted(SUPPORTED_KERNELS)
        )
        raise DeployError(
            f"unsupported kernel {release.strip() or '<unknown>'}: vector-maps.kpm requires "
            f"Linux {expected} ({SUPPORTED_ABI}) structure offsets; refusing to install"
        )


def load_kpm_payload(source: Path) -> bytes:
    if not source.is_file():
        raise DeployError(f"KPM artifact not found: {source}; build Vector first or pass --kpm")
    if source.suffix.lower() == ".zip":
        with ZipFile(source) as archive:
            try:
                payload = archive.read(f"kpm/{KPM_NAME}.kpm")
            except KeyError as error:
                raise DeployError(f"{source} does not contain kpm/{KPM_NAME}.kpm") from error
    else:
        payload = source.read_bytes()
    if not payload.startswith(b"\x7fELF") or KPM_INFO_MARKER not in payload:
        raise DeployError(f"{source} is not a {KPM_NAME} KPM ELF")
    return payload


def parse_kpmctl_status(output: str) -> tuple[str, int | None]:
    state = "unavailable"
    rules = None
    for field in output.strip().split():
        if field == "enabled=1":
            state = "enabled"
        elif field == "enabled=0":
            state = "disabled"
        elif field.startswith("rules="):
            try:
                rules = int(field[6:])
            except ValueError:
                rules = None
    return state, rules


class Adb:
    def __init__(self, serial: str) -> None:
        self.serial = serial

    def run(self, *arguments: str, timeout: int = 30,
            check: bool = True) -> subprocess.CompletedProcess[str]:
        result = subprocess.run(
            ["adb", "-s", self.serial, *arguments],
            capture_output=True, text=True, timeout=timeout,
        )
        if check and result.returncode != 0:
            detail = result.stderr.strip() or result.stdout.strip()
            raise DeployError(f"adb {' '.join(arguments)} failed: {detail}")
        return result

    def shell(self, *arguments: str, check: bool = True, timeout: int = 30) -> str:
        return self.run("shell", *arguments, check=check, timeout=timeout).stdout.strip()

    def su(self, script: str, check: bool = True) -> str:
        return self.shell("su", "-c", shlex.quote(script), check=check)

    def try_su(self, script: str) -> str | None:
        result = self.run("shell", "su", "-c", shlex.quote(script), check=False)
        return result.stdout.strip() if result.returncode == 0 else None


def inspect_device(adb: Adb) -> dict[str, Any]:
    state = adb.run("get-state").stdout.strip()
    if state != "device":
        raise DeployError(f"device state is {state!r}, expected 'device'")
    uid_output = adb.su("id")
    if "uid=0" not in uid_output:
        raise DeployError(f"root shell unavailable: {uid_output}")
    if adb.try_su("test -x /data/adb/apd && echo apatch") != "apatch":
        raise DeployError("APatch (/data/adb/apd) not found; this installer only supports APatch")
    abi = adb.shell("getprop", "ro.product.cpu.abi")
    if abi != SUPPORTED_ABI:
        raise DeployError(f"unsupported ABI {abi!r}; vector-maps.kpm only supports {SUPPORTED_ABI}")
    kernel = adb.shell("uname", "-r")
    require_supported_kernel(kernel)
    vector_installed = adb.try_su(f"test -x {VECTOR_KPMCTL} && echo yes") == "yes"
    installed_hash = None
    hash_output = adb.try_su(f"test -f {DEVICE_KPM_PATH} && sha256sum {DEVICE_KPM_PATH}")
    if hash_output:
        installed_hash = hash_output.split()[0]
    kpmctl_output = adb.try_su(f"{VECTOR_KPMCTL} status") if vector_installed else None
    filter_state, rules = parse_kpmctl_status(kpmctl_output or "")
    return {
        "serial": adb.serial,
        "kernel": kernel,
        "abi": abi,
        "rootImplementation": "apatch",
        "vectorInstalled": vector_installed,
        "kpmInstalled": installed_hash is not None,
        "installedSha256": installed_hash,
        "kernelMapsFilter": filter_state,
        "kernelMapsRules": rules,
    }


def install_payload(adb: Adb, payload: bytes, expected_sha256: str) -> None:
    remote_tmp = f"/data/local/tmp/{KPM_NAME}.{os.getpid()}.kpm"
    staged_tmp = f"{DEVICE_KPM_DIR}/.{KPM_NAME}.kpm.tmp"
    with tempfile.NamedTemporaryFile() as handle:
        handle.write(payload)
        handle.flush()
        adb.run("push", handle.name, remote_tmp, timeout=60)
    script = "\n".join([
        "set -e",
        f"mkdir -p {shlex.quote(DEVICE_KPM_DIR)}",
        f"chown root:root {shlex.quote(DEVICE_KPM_DIR)}",
        f"chmod 0755 {shlex.quote(DEVICE_KPM_DIR)}",
        f"cp {shlex.quote(remote_tmp)} {shlex.quote(staged_tmp)}",
        f"chown root:root {shlex.quote(staged_tmp)}",
        f"chmod 0640 {shlex.quote(staged_tmp)}",
        f"chcon {SELINUX_CONTEXT} {shlex.quote(staged_tmp)} 2>/dev/null || true",
        f"mv -f {shlex.quote(staged_tmp)} {shlex.quote(DEVICE_KPM_PATH)}",
        f"sha256sum {shlex.quote(DEVICE_KPM_PATH)}",
    ])
    try:
        output = adb.su(script)
    finally:
        adb.run("shell", "rm", "-f", remote_tmp, check=False)
        adb.run("shell", "su", "-c", shlex.quote(f"rm -f {staged_tmp}"), check=False)
    actual = output.split()[0] if output else ""
    if actual != expected_sha256:
        raise DeployError(
            f"device KPM sha256 mismatch: expected {expected_sha256}, got {actual or '<missing>'}"
        )


def reboot_and_wait(adb: Adb) -> None:
    adb.run("reboot")
    time.sleep(3)
    adb.run("wait-for-device", timeout=BOOT_TIMEOUT_SECONDS)
    deadline = time.monotonic() + BOOT_TIMEOUT_SECONDS
    while time.monotonic() < deadline:
        if adb.shell("getprop", "sys.boot_completed", check=False, timeout=5) == "1":
            time.sleep(5)
            return
        time.sleep(2)
    raise DeployError(f"device {adb.serial} did not finish booting within {BOOT_TIMEOUT_SECONDS}s")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", help="ADB device serial (e.g. a44b7e24)")
    parser.add_argument(
        "--kpm", type=Path, default=DEFAULT_KPM,
        help="Path to vector-maps.kpm or a Vector ZIP containing kpm/vector-maps.kpm",
    )
    parser.add_argument(
        "--check", action="store_true",
        help="Read-only check; exit 0 only when the kernel maps filter is enabled",
    )
    parser.add_argument(
        "--no-reboot", action="store_true",
        help="Stage the KPM for the next boot without rebooting now",
    )
    arguments = parser.parse_args(argv)

    try:
        adb = Adb(arguments.serial)
        before = inspect_device(adb)
        if arguments.check:
            print(json.dumps(before, ensure_ascii=False))
            return 0 if before["kernelMapsFilter"] == "enabled" else 1

        if not before["vectorInstalled"]:
            raise DeployError("Vector rtvector is not installed; install Vector before loading its KPM")
        payload = load_kpm_payload(arguments.kpm)
        digest = hashlib.sha256(payload).hexdigest()
        changed = before["installedSha256"] != digest
        if changed:
            install_payload(adb, payload, digest)

        needs_reboot = changed or before["kernelMapsFilter"] == "unavailable"
        if needs_reboot and arguments.no_reboot:
            print(json.dumps(before | {
                "kpmInstalled": True,
                "installedSha256": digest,
                "changed": changed,
                "rebooted": False,
                "rebootRequired": True,
            }, ensure_ascii=False))
            return 0
        if needs_reboot:
            reboot_and_wait(adb)

        after = inspect_device(adb)
        if after["kernelMapsFilter"] == "unavailable":
            kernel_log = adb.try_su("dmesg | grep -i vector-module-maps | tail -n 10") or ""
            raise DeployError(
                "KPM is installed but not active in the running kernel"
                + (f": {kernel_log}" if kernel_log else "")
            )
        print(json.dumps(after | {
            "changed": changed,
            "rebooted": needs_reboot,
            "rebootRequired": False,
        }, ensure_ascii=False))
        return 0
    except (DeployError, subprocess.TimeoutExpired, OSError) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
