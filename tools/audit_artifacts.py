"""Inspect all DEX files and native exports in the built module and Vector archives."""

import argparse
import hashlib
import json
from pathlib import Path
import struct
from zipfile import ZipFile


MARKERS = (
    "LSPHooker_", "LSPosed-Bridge", "org/lsposed/lspd", "org.lsposed.lspd",
    "LSPlant", "Vector_", "Dobby", "io/github/dynascope/module/RuntimeEntry",
    "de/robv/android/xposed/XposedBridge", "de/robv/android/xposed/XposedHelpers",
    "de/robv/android/xposed/XC_MethodHook", "runtime_channel_ipc",
)


def exported_symbols(blob):
    if blob[:4] != b"\x7fELF" or blob[5] != 1:
        raise ValueError("expected a little-endian ELF")
    wide = blob[4] == 2
    header = struct.unpack_from("<HHIQQQIHHHHHH" if wide else "<HHIIIIIHHHHHH", blob, 16)
    section_offset, section_size, section_count = header[5], header[10], header[11]
    section_format = "<IIQQQQIIQQ" if wide else "<IIIIIIIIII"
    sections = [struct.unpack_from(section_format, blob, section_offset + index * section_size)
                for index in range(section_count)]
    symbols = set()
    for section in sections:
        if section[1] != 11:
            continue
        strings_section = sections[section[6]]
        strings = blob[strings_section[4]:strings_section[4] + strings_section[5]]
        for offset in range(section[4], section[4] + section[5], section[9]):
            symbol = struct.unpack_from("<IBBHQQ" if wide else "<IIIBBH", blob, offset)
            name, info, visibility, defined = (symbol[0], symbol[1], symbol[2], symbol[3]) if wide else (
                symbol[0], symbol[3], symbol[4], symbol[5])
            if defined and info >> 4 in (1, 2) and visibility & 3 in (0, 3):
                symbols.add(strings[name:].split(b"\0", 1)[0].decode())
    return sorted(symbols)


def inspect_archive(path):
    report = {"path": str(path), "sha256": hashlib.sha256(path.read_bytes()).hexdigest(), "entries": []}
    with ZipFile(path) as archive:
        for name in archive.namelist():
            if not name.endswith((".dex", ".so")):
                continue
            blob = archive.read(name)
            entry = {"path": name, "size": len(blob), "markers": {
                marker: blob.count(marker.encode()) for marker in MARKERS if marker.encode() in blob}}
            if name.endswith(".so"):
                entry["exports"] = exported_symbols(blob)
                if name.endswith("libruntime_channel.so"):
                    assert entry["exports"] == ["JNI_OnLoad", "native_init"], entry
                elif name.endswith("libzygisk.so"):
                    assert entry["exports"] == ["zygisk_module_entry"], entry
            report["entries"].append(entry)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archives", type=Path, nargs="+")
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    report = {"runtimeVerified": False, "archives": [inspect_archive(path) for path in arguments.archives]}
    arguments.output.parent.mkdir(parents=True, exist_ok=True)
    arguments.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print(f"Audited {len(report['archives'])} archives; native export assertions passed. Runtime names require device verification.")


if __name__ == "__main__":
    main()
