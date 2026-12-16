#!/usr/bin/env python3
"""Fast test runner for pc-control server tests.

Uses `pytest -n auto` when pytest + pytest-xdist are available, falling back to
`pytest` or `python3 -m unittest discover -s server/tests`.
"""

from __future__ import annotations

import importlib.util
import os
import subprocess
import sys


def main(argv: list[str] | None = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    tests_dir = os.path.join(repo_root, "server", "tests")

    has_pytest = importlib.util.find_spec("pytest") is not None
    has_xdist = importlib.util.find_spec("xdist") is not None

    if has_pytest:
        cmd = [sys.executable, "-m", "pytest"]
        if has_xdist and not any(a == "-n" or a.startswith("-n") for a in args):
            cmd.extend(["-n", "auto"])
        cmd.append(tests_dir)
        cmd.extend(args)
    else:
        cmd = [sys.executable, "-m", "unittest", "discover", "-s", tests_dir, *args]

    return subprocess.call(cmd, cwd=repo_root)


if __name__ == "__main__":
    raise SystemExit(main())
