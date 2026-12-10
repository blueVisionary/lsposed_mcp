"""Check bundled Vector sources, or restore a separate upstream checkout."""

import argparse
import json
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
PATCH_DIRECTORY = ROOT / "patches/vector"


def git(directory, *arguments, check=True):
    return subprocess.run(
        ["git", "-C", str(directory), *arguments],
        check=check,
        text=True,
        capture_output=True,
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, default=ROOT / "Vector")
    parser.add_argument("--check", action="store_true", help="Verify an already patched checkout without changing it")
    arguments = parser.parse_args()
    target = arguments.directory.resolve()
    if target == (ROOT / "Vector").resolve():
        sources = json.loads((PATCH_DIRECTORY / "source-repositories.json").read_text())
        required = [ROOT / source["path"] for source in sources]
        required += [target / "gradlew", target / "settings.gradle.kts"]
        missing = [str(path) for path in required if not path.exists()]
        if missing:
            raise SystemExit("Bundled Vector sources are incomplete; restore them from this repository:\n" + "\n".join(missing))
        print(f"Bundled Vector sources and {len(sources) - 1} dependencies are present at {target}.")
        return
    upstream = json.loads((PATCH_DIRECTORY / "upstream.json").read_text())
    if not target.exists():
        if arguments.check:
            raise SystemExit(f"Vector checkout does not exist: {target}")
        subprocess.run(["git", "clone", "--no-checkout", upstream["repository"], str(target)], check=True)
        git(target, "checkout", "--detach", upstream["commit"])

    if Path(git(target, "rev-parse", "--show-toplevel").stdout.strip()).resolve() != target:
        raise SystemExit(f"Not a separate Vector Git checkout: {target}")
    revision = git(target, "rev-parse", "HEAD").stdout.strip()
    if revision != upstream["commit"]:
        raise SystemExit(f"Vector must be at {upstream['commit']}; found {revision}. Existing files were preserved.")

    patches = [str(PATCH_DIRECTORY / name) for name in upstream["patches"]]
    applied = git(target, "apply", "--reverse", "--check", *patches, check=False)
    if applied.returncode == 0:
        print("Vector integration patches are already applied.")
    elif arguments.check:
        raise SystemExit("Vector integration patches are missing or differ from the recorded changes.")
    else:
        applicable = git(target, "apply", "--check", *patches, check=False)
        if applicable.returncode:
            raise SystemExit("Cannot apply Vector patches; existing files were preserved.\n" + applicable.stderr)
        git(target, "apply", *patches)
        print("Applied Vector integration patches.")

    if not arguments.check:
        subprocess.run(["git", "-C", str(target), "submodule", "update", "--init", "--recursive"], check=True)
    for relative_path, names in upstream.get("submodule_patches", {}).items():
        submodule = target / relative_path
        patches = [str(PATCH_DIRECTORY / name) for name in names]
        if not submodule.is_dir():
            raise SystemExit(
                f"Submodule is not initialized, cannot handle its patches: {submodule}")
        applied = git(submodule, "apply", "--reverse", "--check", *patches, check=False)
        if applied.returncode == 0:
            continue
        if arguments.check:
            raise SystemExit(
                "Submodule patches are missing or differ from the recorded changes: "
                f"{relative_path}")
        applicable = git(submodule, "apply", "--check", *patches, check=False)
        if applicable.returncode:
            raise SystemExit(
                f"Cannot apply submodule patches for {relative_path}; existing files were preserved.\n"
                + applicable.stderr)
        git(submodule, "apply", *patches)
        print(f"Applied submodule patches for {relative_path}.")
    print(f"Vector ready at {target} ({revision}).")


if __name__ == "__main__":
    main()
