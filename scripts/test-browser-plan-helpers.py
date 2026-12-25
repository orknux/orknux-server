#!/usr/bin/env python3
"""Regression tests for scripts/browser-plan-helpers.py (#112)."""

from __future__ import annotations

import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT_PATH = Path(__file__).resolve().parent / "browser-plan-helpers.py"
SPEC = importlib.util.spec_from_file_location("browser_plan_helpers", SCRIPT_PATH)
assert SPEC and SPEC.loader
helpers = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(helpers)

GIT_ENV = {
    **os.environ,
    "GIT_AUTHOR_NAME": "Test",
    "GIT_AUTHOR_EMAIL": "test@orknux.invalid",
    "GIT_COMMITTER_NAME": "Test",
    "GIT_COMMITTER_EMAIL": "test@orknux.invalid",
    "GIT_ALLOW_PROTOCOL": "file",
}


def git(cwd: Path, *args: str) -> str:
    res = subprocess.run(
        ["git", *args],
        cwd=cwd,
        env=GIT_ENV,
        capture_output=True,
        text=True,
        check=True,
    )
    return res.stdout.strip()


class BrowserPlanHelpersTests(unittest.TestCase):
    def test_expands_submodule_pin_update_and_multi_commit_push(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            ui_remote = root / "ui-remote"
            ui_remote.mkdir()
            git(ui_remote, "init", "-q")
            (ui_remote / "scripts").mkdir()
            (ui_remote / "scripts/turn-check.mjs").write_text("// v1\n", encoding="utf-8")
            git(ui_remote, "add", ".")
            git(ui_remote, "commit", "-qm", "ui v1")

            server = root / "server"
            server.mkdir()
            git(server, "init", "-q")
            (server / "app.txt").write_text("v1\n", encoding="utf-8")
            git(server, "add", ".")
            git(server, "commit", "-qm", "server v1")
            git(server, "-c", "protocol.file.allow=always", "submodule", "add", "-q", str(ui_remote), "orknux-ui")
            git(server, "commit", "-qm", "add ui submodule")
            before_sha = git(server, "rev-parse", "HEAD")

            # Commit 1: server file change
            (server / "app.txt").write_text("v2\n", encoding="utf-8")
            git(server, "add", "app.txt")
            git(server, "commit", "-qm", "server v2")

            # Commit 2: update ui submodule with a changed check script
            sub = server / "orknux-ui"
            (sub / "scripts/turn-check.mjs").write_text("// v2\n", encoding="utf-8")
            (sub / "src").mkdir()
            (sub / "src/Boxes.tsx").write_text("// boxes\n", encoding="utf-8")
            git(sub, "add", ".")
            git(sub, "commit", "-qm", "ui v2")
            git(server, "add", "orknux-ui")
            git(server, "commit", "-qm", "bump ui pin")

            # Multi-commit push using before_sha includes BOTH commit 1 (app.txt) and commit 2 (expanded orknux-ui paths)
            paths = helpers.collect_changed_files(server, before_sha=before_sha)
            self.assertIn("app.txt", paths)
            self.assertIn("orknux-ui", paths)
            self.assertIn("orknux-ui/scripts/turn-check.mjs", paths)
            self.assertIn("orknux-ui/src/Boxes.tsx", paths)

    def test_merge_timings_preserves_independent_updates_from_full_snapshots(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            base = root / "base.json"
            s1 = root / "s1.json"
            s2 = root / "s2.json"
            bad = root / "bad.json"
            base.write_text(json.dumps({"a": 1000, "b": 2000, "unchanged": 500}), encoding="utf-8")
            # Shard 1 carries full snapshot and updates "a" + adds "c"
            s1.write_text(json.dumps({"a": 1200, "b": 2000, "unchanged": 500, "c": 3000}), encoding="utf-8")
            # Shard 2 carries full snapshot (with stale "a": 1000) and updates "b" + adds "d"
            s2.write_text(json.dumps({"a": 1000, "b": 2500, "unchanged": 500, "d": 4000, "bad": -5, "flag": True}), encoding="utf-8")
            bad.write_text("{corrupt", encoding="utf-8")

            merged = helpers.merge_timings(base, [s1, s2, bad, root / "missing.json"])
            self.assertEqual(
                merged,
                {"a": 1200, "b": 2500, "c": 3000, "d": 4000, "unchanged": 500},
            )


if __name__ == "__main__":
    unittest.main(verbosity=2)
