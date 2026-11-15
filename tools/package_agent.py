"""Package the built Android Agent APK as a Magisk/APatch module."""

from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "android/agent/build/outputs/apk/debug/agent-debug.apk"
PROBE_APK = ROOT / "android/probe/build/outputs/apk/debug/probe-debug.apk"
MODULE = ROOT / "android/root-module"
OUTPUT = ROOT / "dist/lsposed-mcp-agent.zip"


def main() -> None:
    if not APK.is_file() or not PROBE_APK.is_file():
        raise SystemExit("Build the Agent and probe APKs first")
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    with ZipFile(OUTPUT, "w", ZIP_DEFLATED) as archive:
        archive.write(APK, "agent.apk")
        archive.write(PROBE_APK, "probe.apk")
        for name in ("module.prop", "service.sh", "sepolicy.rule", "uninstall.sh"):
            metadata = ZipInfo(name)
            metadata.compress_type = ZIP_DEFLATED
            metadata.external_attr = (0o755 if name.endswith(".sh") else 0o644) << 16
            archive.writestr(metadata, (MODULE / name).read_bytes())
    print(OUTPUT)


if __name__ == "__main__":
    main()
