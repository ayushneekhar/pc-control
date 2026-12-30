#!/usr/bin/env python3
"""Copy the web ticket icons to Android, or verify byte-for-byte parity with --check."""
import sys
from pathlib import Path

ANDROID = Path(__file__).resolve().parents[1]
ART = ANDROID.parent / "web/src/components/places/stamps"
DRAWABLE = ANDROID / "app/src/main/res/drawable-nodpi"


if __name__ == "__main__":
    check = "--check" in sys.argv
    if not check:
        DRAWABLE.mkdir(exist_ok=True)
    for name in ("train", "flight", "stay", "bus", "activity", "other"):
        source = (ART / f"{name}.webp").read_bytes()
        target = DRAWABLE / f"ic_trip_stamp_{name}.webp"
        if check:
            if not target.exists() or target.read_bytes() != source:
                sys.exit(f"Stale {target.name}. Run python3 android/icons/sync-stamps.py")
        else:
            target.write_bytes(source)
