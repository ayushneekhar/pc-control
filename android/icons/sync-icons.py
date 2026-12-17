#!/usr/bin/env python3
"""Vendor the material-icons-extended icons imported by Android modules into :icons.

material-icons-extended is a 36 MB AAR that dominated dexing/R8 time, so it is not a
dependency. This script finds every `androidx.compose.material.icons.*` import across all
Android modules (`:app`, `:core`, `:feature-watch`, and any sibling app/library modules),
and copies the unmodified upstream source of each icon that material-icons-core lacks.
Packages are kept as upstream, so module code imports icons exactly as documented by Google.

Run after adding or removing an icon import (no Gradle needed):

    python3 android/icons/sync-icons.py           # update icons/src
    python3 android/icons/sync-icons.py --check   # offline: fail if an import is missing
"""
import hashlib
import io
import re
import sys
import urllib.request
import zipfile
from pathlib import Path

VERSION = "1.7.8"  # material-icons-* version pinned by the Compose BOM
BASE = "https://dl.google.com/android/maven2/androidx/compose/material"
SHA1 = {
    "material-icons-core-android": "1a531b2b075ae0d42a724108153e0021ebd69f52",
    "material-icons-extended-android": "fd5e20a9a49831a8c9ce04b7012d1ea5ff755a7c",
}
HERE = Path(__file__).resolve().parent
ANDROID_ROOT = HERE.parent
OUT = HERE / "src" / "main" / "kotlin"
CORE_LIST = HERE / "core-icons.txt"
PKG = "androidx/compose/material/icons/"
IMPORT = re.compile(
    r"^import androidx\.compose\.material\.icons\."
    r"((?:automirrored\.)?(?:filled|outlined|rounded|sharp|twotone)\.(?:\w+|\*))",
    re.M,
)


def module_src_dirs() -> list[Path]:
    return [
        mod / "src"
        for mod in sorted(ANDROID_ROOT.iterdir())
        if mod.is_dir() and mod.name != HERE.name and (mod / "src").is_dir()
    ]


def used_icons() -> set[str]:
    used = set()
    for src_dir in module_src_dirs():
        for path in src_dir.rglob("*.kt"):
            for name in IMPORT.findall(path.read_text(encoding="utf-8")):
                if name.endswith("*"):
                    sys.exit(f"{path}: wildcard icon imports are not supported ({name})")
                used.add(name.replace(".", "/"))
    return used


def load(artifact: str) -> dict[str, bytes]:
    """Map 'rounded/Tv' -> Kotlin source for one verified sources jar."""
    url = f"{BASE}/{artifact}/{VERSION}/{artifact}-{VERSION}-sources.jar"
    with urllib.request.urlopen(url, timeout=120) as response:
        data = response.read()
    if hashlib.sha1(data).hexdigest() != SHA1[artifact]:
        sys.exit(f"checksum mismatch for {url}")
    icons = {}
    with zipfile.ZipFile(io.BytesIO(data)) as jar:
        for entry in jar.namelist():
            _, found, name = entry.partition(PKG)
            if found and name.endswith(".kt") and "/" in name:
                icons[name.removesuffix(".kt")] = jar.read(entry)
    return icons


def vendored() -> set[str]:
    root = OUT / PKG
    return {p.relative_to(root).with_suffix("").as_posix() for p in root.rglob("*.kt")}


def main() -> None:
    used = used_icons()
    if "--check" in sys.argv[1:]:
        missing = used - vendored() - set(CORE_LIST.read_text().split())
        if missing:
            sys.exit(
                "Icons not available: " + ", ".join(sorted(missing))
                + "\nRun: python3 android/icons/sync-icons.py"
            )
        print(f"All {len(used)} imported icons are available.")
        return

    core = load("material-icons-core-android")
    extended = load("material-icons-extended-android")
    unknown = used - core.keys() - extended.keys()
    if unknown:
        sys.exit("No such Material icon: " + ", ".join(sorted(unknown)))
    wanted = used - core.keys()
    for name in vendored() - wanted:
        (OUT / PKG / f"{name}.kt").unlink()
    for name in wanted:
        target = OUT / PKG / f"{name}.kt"
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(extended[name])
    CORE_LIST.write_text("\n".join(sorted(core)) + "\n")
    print(f"{len(used)} icons used: {len(used & core.keys())} from core, {len(wanted)} vendored.")


if __name__ == "__main__":
    main()
