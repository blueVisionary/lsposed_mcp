"""Pair a rooted ADB device with a pinned TLS certificate for network access."""

import json
import os
import secrets
import subprocess
import sys
from pathlib import Path


STATE = Path.home() / ".local/share/lsposed-mcp"


def run(*arguments: str) -> str:
    result = subprocess.run(arguments, check=True, capture_output=True, text=True, timeout=30)
    return result.stdout.strip()


def main(serial: str) -> None:
    identity = json.loads(run("adb", "-s", serial, "shell", "su", "-c",
                              "cat /data/adb/runtime_analysis_service/identity.json"))
    device_id = identity["deviceId"]
    directory = STATE / "devices" / device_id
    directory.mkdir(parents=True, exist_ok=True)
    os.chmod(directory, 0o700)
    key = directory / "server.key"
    cert = directory / "server.crt"
    package = directory / "server.p12"
    password = secrets.token_hex(24)
    run("openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes",
        "-keyout", str(key), "-out", str(cert), "-days", "365",
        "-subj", f"/CN=lsposed-mcp-{device_id}")
    run("openssl", "pkcs12", "-export", "-inkey", str(key), "-in", str(cert),
        "-out", str(package), "-passout", f"pass:{password}")
    os.chmod(key, 0o600)
    os.chmod(package, 0o600)
    password_file = directory / "server.password"
    password_file.write_text(password)
    os.chmod(password_file, 0o600)
    run("adb", "-s", serial, "push", str(package), "/data/local/tmp/lsposed-mcp-server.p12")
    run("adb", "-s", serial, "push", str(password_file), "/data/local/tmp/lsposed-mcp-password")
    run("adb", "-s", serial, "shell", "su", "-c",
        "cp /data/local/tmp/lsposed-mcp-server.p12 /data/adb/runtime_analysis_service/server.p12 && "
        "cp /data/local/tmp/lsposed-mcp-password /data/adb/runtime_analysis_service/server.password && "
        "chmod 600 /data/adb/runtime_analysis_service/server.p12 /data/adb/runtime_analysis_service/server.password && "
        "rm /data/local/tmp/lsposed-mcp-server.p12 /data/local/tmp/lsposed-mcp-password")
    bundle = STATE / "trusted-phones.pem"
    bundle.write_text("".join(path.read_text() for path in (STATE / "devices").glob("*/server.crt")))
    os.chmod(bundle, 0o600)
    print(f"Paired {device_id}; set LSPOSED_CA_CERT={bundle}")
    print("Restart the Agent process or reboot the phone to enable its TLS listener.")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("usage: python tools/provision_tls.py ADB_SERIAL")
    main(sys.argv[1])
