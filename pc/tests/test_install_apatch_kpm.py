import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
from zipfile import ZipFile

import pytest


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("install_apatch_kpm", ROOT / "tools/install_apatch_kpm.py")
assert SPEC and SPEC.loader
kpm_installer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(kpm_installer)

PAYLOAD = b"\x7fELF" + b"\x00" * 64 + b"name=vector-module-maps\x00"
DIGEST = hashlib.sha256(PAYLOAD).hexdigest()
SUPPORTED_RELEASE = "5.15.167-android13-8-00014-gbf0a81a7f319-ab13297889"
SUPPORTED_RELEASE_510 = "5.10.236-android12-9-00003-gfb24cf99ad97-ab14313284"


class FakeAdb:
    def __init__(self, serial: str = "test-serial", *, kernel: str = SUPPORTED_RELEASE,
                 apatch: bool = True, abi: str = "arm64-v8a", root: bool = True,
                 vector_installed: bool = True, installed_sha256: str | None = None,
                 status: str | None = None, post_install_sha256: str | None = None) -> None:
        self.serial = serial
        self.kernel = kernel
        self.apatch = apatch
        self.abi = abi
        self.root = root
        self.vector_installed = vector_installed
        self.installed_sha256 = installed_sha256
        self.status = status
        self.post_install_sha256 = post_install_sha256
        self.calls: list[tuple[str, ...]] = []

    def run(self, *arguments: str, timeout: int = 30, check: bool = True):
        self.calls.append(arguments)
        if arguments and arguments[0] == "push":
            self.installed_sha256 = self.post_install_sha256 or DIGEST
            self.status = self.status or "enabled=1 rules=1"
        if arguments == ("get-state",):
            stdout = "device\n"
        elif arguments == ("shell", "getprop", "sys.boot_completed"):
            stdout = "1\n"
        else:
            stdout = ""
        return subprocess.CompletedProcess(arguments, 0, stdout, "")

    def shell(self, *arguments: str, check: bool = True, timeout: int = 30) -> str:
        assert "get-state" not in arguments, "get-state is a host adb command, not a device shell command"
        self.calls.append(arguments)
        if arguments == ("getprop", "ro.product.cpu.abi"):
            return self.abi
        if arguments == ("uname", "-r"):
            return self.kernel
        if arguments == ("getprop", "sys.boot_completed"):
            return "1"
        return ""

    def su(self, script: str, check: bool = True) -> str:
        self.calls.append(("su", script))
        if script == "id":
            return "uid=0(root) gid=0(root)" if self.root else "uid=2000(shell)"
        if "mv -f" in script:
            return f"{self.installed_sha256}  {kpm_installer.DEVICE_KPM_PATH}"
        return ""

    def try_su(self, script: str) -> str | None:
        self.calls.append(("try_su", script))
        if script == "test -x /data/adb/apd && echo apatch":
            return "apatch" if self.apatch else None
        if script == f"test -x {kpm_installer.VECTOR_KPMCTL} && echo yes":
            return "yes" if self.vector_installed else None
        if script.startswith("test -f "):
            return f"{self.installed_sha256}  {kpm_installer.DEVICE_KPM_PATH}" if self.installed_sha256 else None
        if script == f"{kpm_installer.VECTOR_KPMCTL} status":
            return self.status
        if script.startswith("dmesg "):
            return ""
        return None

    @property
    def wrote(self) -> bool:
        return any(call[0] in {"push", "reboot"} for call in self.calls)


@pytest.fixture
def kpm_file(tmp_path: Path) -> Path:
    path = tmp_path / "vector-maps.kpm"
    path.write_bytes(PAYLOAD)
    return path


@pytest.mark.parametrize("release", [SUPPORTED_RELEASE, "5.15.167", SUPPORTED_RELEASE_510, "5.10.236"])
def test_supported_kernel_passes(release: str) -> None:
    kpm_installer.require_supported_kernel(release)


@pytest.mark.parametrize("release", [
    "5.15.166-android13-8-00014",
    "5.15.168-android13-8-00014",
    "6.1.75-android14-11",
    "5.10.198-android13-4",
    "unknown",
])
def test_unsupported_kernel_rejected(release: str) -> None:
    with pytest.raises(kpm_installer.DeployError, match="unsupported kernel"):
        kpm_installer.require_supported_kernel(release)


def test_load_kpm_payload_from_file_and_vector_zip(tmp_path: Path, kpm_file: Path) -> None:
    assert kpm_installer.load_kpm_payload(kpm_file) == PAYLOAD
    bundle = tmp_path / "Vector.zip"
    with ZipFile(bundle, "w") as archive:
        archive.writestr("kpm/vector-module-maps.kpm", PAYLOAD)
    assert kpm_installer.load_kpm_payload(bundle) == PAYLOAD


def test_load_kpm_payload_rejects_wrong_module(tmp_path: Path) -> None:
    wrong = tmp_path / "wrong.kpm"
    wrong.write_bytes(b"\x7fELF" + b"name=other-module\x00")
    with pytest.raises(kpm_installer.DeployError, match="not a vector-module-maps KPM ELF"):
        kpm_installer.load_kpm_payload(wrong)


def test_refuses_unsupported_kernel_without_writing(monkeypatch, kpm_file: Path) -> None:
    fake = FakeAdb(kernel="6.1.75-android14-11")
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file)]) == 2
    assert not fake.wrote


def test_refuses_non_apatch_without_writing(monkeypatch, kpm_file: Path) -> None:
    fake = FakeAdb(apatch=False)
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file)]) == 2
    assert not fake.wrote


def test_refuses_missing_vector_without_writing(monkeypatch, kpm_file: Path) -> None:
    fake = FakeAdb(vector_installed=False)
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file)]) == 2
    assert not fake.wrote


def test_installs_reboots_and_verifies(monkeypatch, kpm_file: Path, capsys) -> None:
    fake = FakeAdb()
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    monkeypatch.setattr(kpm_installer.time, "sleep", lambda seconds: None)

    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file)]) == 0
    report = json.loads(capsys.readouterr().out)
    assert report["changed"] is True
    assert report["rebooted"] is True
    assert report["rebootRequired"] is False
    assert report["kernelMapsFilter"] == "enabled"
    assert report["kernelMapsRules"] == 1
    assert ("reboot",) in fake.calls


def test_no_reboot_stages_for_next_boot(monkeypatch, kpm_file: Path, capsys) -> None:
    fake = FakeAdb()
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)

    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file), "--no-reboot"]) == 0
    report = json.loads(capsys.readouterr().out)
    assert report["kpmInstalled"] is True
    assert report["installedSha256"] == DIGEST
    assert report["rebooted"] is False
    assert report["rebootRequired"] is True
    assert ("reboot",) not in fake.calls


def test_idempotent_when_matching_kpm_already_active(monkeypatch, kpm_file: Path, capsys) -> None:
    fake = FakeAdb(installed_sha256=DIGEST, status="enabled=1 rules=2")
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)

    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file)]) == 0
    report = json.loads(capsys.readouterr().out)
    assert report["changed"] is False
    assert report["rebooted"] is False
    assert report["kernelMapsRules"] == 2
    assert not fake.wrote


def test_replacing_loaded_kpm_reboots_to_activate(monkeypatch, kpm_file: Path, capsys) -> None:
    fake = FakeAdb(installed_sha256="00" * 32, status="enabled=1 rules=1")
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    monkeypatch.setattr(kpm_installer.time, "sleep", lambda seconds: None)

    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file)]) == 0
    report = json.loads(capsys.readouterr().out)
    assert report["changed"] is True
    assert report["rebooted"] is True
    assert ("reboot",) in fake.calls


def test_sha256_mismatch_fails(monkeypatch, kpm_file: Path) -> None:
    fake = FakeAdb(post_install_sha256="ff" * 32)
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    assert kpm_installer.main(["test-serial", "--kpm", str(kpm_file), "--no-reboot"]) == 2


def test_check_mode_is_read_only(monkeypatch, capsys) -> None:
    fake = FakeAdb(status="enabled=1 rules=1")
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    assert kpm_installer.main(["test-serial", "--check"]) == 0
    assert not fake.wrote

    fake = FakeAdb()
    monkeypatch.setattr(kpm_installer, "Adb", lambda serial: fake)
    assert kpm_installer.main(["test-serial", "--check"]) == 1
    assert not fake.wrote
