#!/usr/bin/env python3
"""Self-contained regression tests for scripts/ci-guard.py (#109)."""

from __future__ import annotations

import importlib.util
import os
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

    def test_box_preflight_repo_checks_fail_closed(self) -> None:
        preflight = SCRIPT_PATH.parent / "box-preflight.sh"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            # Stub tools on PATH so this test isolates --repo verification on any host.
            bin_dir = root / "bin"
            bin_dir.mkdir()
            for cmd, body in [
                ("java", "#!/bin/sh\nexit 0\n"),
                ("fc-list", "#!/bin/sh\necho 'DejaVu Sans'\n"),
                ("node", "#!/bin/sh\nexit 0\n"),
                ("npm", "#!/bin/sh\nexit 0\n"),
            ]:
                p = bin_dir / cmd
                p.write_text(body, encoding="utf-8")
                p.chmod(0o755)
            env = {
                **os.environ,
                "PATH": f"{bin_dir}:{os.environ.get('PATH', '')}",
                "GIT_AUTHOR_NAME": "Test",
                "GIT_AUTHOR_EMAIL": "test@orknux.invalid",
                "GIT_COMMITTER_NAME": "Test",
                "GIT_COMMITTER_EMAIL": "test@orknux.invalid",
                "GIT_ALLOW_PROTOCOL": "file",
            }

            # 1. Package-only directory (no .git / .gitmodules) must FAIL closed.
            pkg_only = root / "pkg-only"
            write_file(pkg_only, "orknux-ui/package.json", "{}\n")
            r1 = subprocess.run(
                ["bash", str(preflight), "--with-ui", "--repo", str(pkg_only)],
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(r1.returncode, 0, r1.stdout + r1.stderr)
            self.assertIn(".gitmodules missing", r1.stderr)

            # 2. Properly initialized submodule at pinned revision must PASS.
            ui_remote = root / "ui-remote"
            ui_remote.mkdir()
            subprocess.run(["git", "init", "-q"], cwd=ui_remote, env=env, check=True)
            write_file(ui_remote, "package.json", '{"name":"orknux-ui"}\n')
            subprocess.run(["git", "add", "."], cwd=ui_remote, env=env, check=True)
            subprocess.run(["git", "commit", "-qm", "ui v1"], cwd=ui_remote, env=env, check=True)

            repo = root / "repo"
            repo.mkdir()
            subprocess.run(["git", "init", "-q"], cwd=repo, env=env, check=True)
            subprocess.run(
                ["git", "-c", "protocol.file.allow=always", "submodule", "add", "-q", str(ui_remote), "orknux-ui"],
                cwd=repo,
                env=env,
                check=True,
            )
            subprocess.run(["git", "commit", "-qm", "pin ui"], cwd=repo, env=env, check=True)

            r2 = subprocess.run(
                ["bash", str(preflight), "--with-ui", "--repo", str(repo)],
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertEqual(r2.returncode, 0, r2.stdout + r2.stderr)
            self.assertIn("box-preflight: OK", r2.stdout)

            # 3. Mismatched submodule pin (+ status) must FAIL.
            write_file(repo / "orknux-ui", "extra.txt", "drift\n")
            subprocess.run(["git", "add", "extra.txt"], cwd=repo / "orknux-ui", env=env, check=True)
            subprocess.run(["git", "commit", "-qm", "drift"], cwd=repo / "orknux-ui", env=env, check=True)
            r3 = subprocess.run(
                ["bash", str(preflight), "--with-ui", "--repo", str(repo)],
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(r3.returncode, 0, r3.stdout + r3.stderr)
            self.assertIn("does not match pinned revision", r3.stderr)

    def test_scan_image_layers_rejects_unreadable_and_catches_compressed_sentinel(self) -> None:
        import io
        import json
        import tarfile

        scanner_path = SCRIPT_PATH.parent / "scan-image-layers.py"
        spec = importlib.util.spec_from_file_location("scan_image_layers", scanner_path)
        assert spec and spec.loader
        scanner = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(scanner)

        def make_layer(files: dict[str, bytes], mode: str = "w:gz") -> bytes:
            buf = io.BytesIO()
            with tarfile.open(fileobj=buf, mode=mode) as tf:
                for name, data in files.items():
                    info = tarfile.TarInfo(name=name)
                    info.size = len(data)
                    tf.addfile(info, io.BytesIO(data))
            return buf.getvalue()

        def make_saved_image(path: Path, layers: dict[str, bytes]) -> None:
            manifest = [{"Config": "config.json", "Layers": list(layers.keys())}]
            with tarfile.open(path, "w") as outer:
                for name, data in [
                    ("manifest.json", json.dumps(manifest).encode("utf-8")),
                    ("config.json", b"{}"),
                    *layers.items(),
                ]:
                    info = tarfile.TarInfo(name=name)
                    info.size = len(data)
                    outer.addfile(info, io.BytesIO(data))

        sentinel = b"SENTINEL_TEST_VALUE"
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)

            # 1. Clean compressed layer passes.
            clean_tar = root / "clean.tar"
            make_saved_image(clean_tar, {"blobs/sha256/layer1.tar.gz": make_layer({"workspace/ok.txt": b"clean"})})
            hits, count = scanner.scan_saved_image(clean_tar, sentinel)
            self.assertEqual(hits, [])
            self.assertEqual(count, 1)

            # 2. Sentinel inside a gzip-compressed layer is caught.
            leaked_tar = root / "leaked.tar"
            make_saved_image(
                leaked_tar,
                {"blobs/sha256/layer1.tar.gz": make_layer({"workspace/.git/config": b"token=" + sentinel})},
            )
            hits, count = scanner.scan_saved_image(leaked_tar, sentinel)
            self.assertEqual(count, 1)
            self.assertEqual(hits, ["blobs/sha256/layer1.tar.gz::workspace/.git/config"])

            # 3. Unreadable / corrupt referenced layer fails hard instead of silently skipping.
            corrupt_tar = root / "corrupt.tar"
            make_saved_image(corrupt_tar, {"blobs/sha256/broken.tar.zst": b"not-a-valid-tar-stream"})
            with self.assertRaisesRegex(ValueError, "unreadable layer"):
                scanner.scan_saved_image(corrupt_tar, sentinel)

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
