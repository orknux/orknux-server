#!/usr/bin/env python3
"""Self-contained regression tests for scripts/ci-guard.py (#109)."""

from __future__ import annotations

import importlib.util
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_PATH = Path(__file__).resolve().parent / "ci-guard.py"
SPEC = importlib.util.spec_from_file_location("ci_guard", SCRIPT_PATH)
assert SPEC and SPEC.loader
ci_guard = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ci_guard)


def write_file(root: Path, rel: str, content: str | bytes) -> None:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(content, bytes):
        path.write_bytes(content)
    else:
        path.write_text(content, encoding="utf-8")


class CiGuardTests(unittest.TestCase):
    def make_clean_repo(self, tmp: Path) -> None:
        write_file(
            tmp,
            "app/src/main/kotlin/io/mszymanski/orknux/server/mcp/AlphaTools.kt",
            '''
            package io.mszymanski.orknux.server.mcp
            class AlphaTools {
                companion object {
                    const val ALPHA_READ = "orknux_alpha_read"
                }
                fun specs() = listOf(
                    ToolSpec(ALPHA_READ, "Read alpha"),
                    ToolSpec(name = "orknux_alpha_write", description = "Write alpha"),
                )
            }
            ''',
        )
        write_file(
            tmp,
            "app/src/main/resources/db/migration/postgresql/V766__alpha.sql",
            "SELECT 1;\n",
        )
        write_file(
            tmp,
            "app/src/main/resources/db/migration/sqlite/V445__alpha.sql",
            "SELECT 1;\n",
        )
        write_file(
            tmp,
            "app/src/test/kotlin/io/mszymanski/orknux/server/AlphaTest.kt",
            "class AlphaTest {\n}\n",
        )

    def test_clean_repo_passes(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_clean_repo(root)
            res = ci_guard.run_guards(root)
            for name, problems in res["guards"].items():
                self.assertEqual(problems, [], f"unexpected problems in {name}")
            self.assertEqual(res["counts"]["orknux_tools"], 2)
            self.assertEqual(res["counts"]["migrations"]["postgresql"], 1)
            self.assertEqual(res["counts"]["migrations"]["sqlite"], 1)
            self.assertEqual(res["counts"]["test_classes"], 1)

    def test_catches_duplicate_orknux_tool_across_files_and_reordered_named_args(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_clean_repo(root)
            write_file(
                root,
                "app/src/main/kotlin/io/mszymanski/orknux/server/mcp/BetaTools.kt",
                '''
                package io.mszymanski.orknux.server.mcp
                class BetaTools {
                    fun specs() = listOf(
                        ToolSpec(
                            description = "Reordered named args collision",
                            parameters = emptyList(),
                            name = "orknux_alpha_read",
                        ),
                        // ToolSpec("orknux_alpha_write", "Commented out, should be ignored")
                    )
                }
                ''',
            )
            problems, _ = ci_guard.check_duplicate_orknux_tools(root)
            self.assertEqual(len(problems), 1)
            self.assertIn("orknux_alpha_read", problems[0])

    def test_catches_colliding_flyway_migrations_including_zero_padding(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_clean_repo(root)
            write_file(
                root,
                "app/src/main/resources/db/migration/postgresql/V0766__beta.sql",
                "SELECT 2;\n",
            )
            write_file(
                root,
                "app/src/main/resources/db/migration/sqlite/V445__beta.sql",
                "SELECT 2;\n",
            )
            problems, _ = ci_guard.check_flyway_migrations(root)
            self.assertEqual(len(problems), 2)
            self.assertTrue(any("postgresql migration V766" in p for p in problems))
            self.assertTrue(any("sqlite migration V445" in p for p in problems))

    def test_catches_duplicate_test_classes_across_packages(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.make_clean_repo(root)
            write_file(
                root,
                "app/src/test/kotlin/io/mszymanski/orknux/server/other/AlphaTest.kt",
                "internal class AlphaTest {\n}\n",
            )
            problems, _ = ci_guard.check_duplicate_test_classes(root)
            self.assertEqual(len(problems), 1)
            self.assertIn("AlphaTest", problems[0])

    def test_catches_stray_screenshots(self) -> None:
        problems = ci_guard.check_stray_shots(
            [
                ".shots/screen.png",
                "app/.shots/fail.png",
                "scripts/suite/shots/x.png",
                "docs/screenshots/ok.png",
                ".shots/readme.txt",
            ]
        )
        self.assertEqual(len(problems), 3)

    def test_catches_conflict_markers_lf_and_crlf_and_skips_binary(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            left = "<" * 7 + " HEAD"
            mid = "=" * 7
            right = ">" * 7 + " main"
            write_file(root, "src/bad_lf.kt", f"{left}\na\n{mid}\nb\n{right}\n")
            write_file(
                root,
                "src/bad_crlf.kt",
                f"{left}\r\na\r\n{mid}\r\nb\r\n{right}\r\n".encode("utf-8"),
            )
            write_file(root, "src/bin.dat", b"\x89PNG\x00" + left.encode("utf-8"))
            write_file(root, "src/ok.kt", f"// not at start: {left}\n")
            problems = ci_guard.check_conflict_markers(
                root, ["src/bad_lf.kt", "src/bad_crlf.kt", "src/bin.dat", "src/ok.kt"]
            )
            self.assertEqual(len(problems), 6)

    def test_git_ls_files_z_catches_non_ascii_paths(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            left = "<" * 7 + " HEAD"
            mid = "=" * 7
            right = ">" * 7 + " main"
            write_file(root, ".shots/żółć.png", b"\x89PNG\x00")
            write_file(root, "src/żółć.kt", f"{left}\na\n{mid}\nb\n{right}\n")
            subprocess.run(
                ["git", "add", "--", ".shots/żółć.png", "src/żółć.kt"],
                cwd=root,
                check=True,
            )
            res = ci_guard.run_guards(root)
            shots = res["guards"]["stray_screenshots"]
            conflicts = res["guards"]["conflict_markers"]
            self.assertEqual(len(shots), 1)
            self.assertIn(".shots/żółć.png", shots[0])
            self.assertEqual(len(conflicts), 3)
            self.assertTrue(all("src/żółć.kt" in c for c in conflicts))

    def test_cli_exits_zero_on_real_repo(self) -> None:
        repo_root = SCRIPT_PATH.parent.parent
        res = subprocess.run(
            [sys.executable, str(SCRIPT_PATH), "--root", str(repo_root)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("all guards pass", res.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
