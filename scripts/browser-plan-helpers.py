#!/usr/bin/env python3
"""Helpers for sharded browser-suite CI planning (#112).

Subcommands:
  changed-files  Write changed paths (including expanded orknux-ui submodule
                 pin diffs) to an output file for --changed-files.
  merge-timings  Merge one or more per-shard timings.json files onto a base
                 snapshot so the next run's LPT sharding has fresh durations.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

ZERO_SHA = "0" * 40


def _git_lines(cwd: Path, args: list[str]) -> list[str]:
    res = subprocess.run(
        ["git", *args],
        cwd=cwd,
        capture_output=True,
        check=False,
    )
    if res.returncode != 0:
        return []
    return [
        raw.decode("utf-8", errors="surrogateescape")
        for raw in res.stdout.split(b"\x00")
        if raw
    ]


def _git_rev(cwd: Path, spec: str) -> str | None:
    res = subprocess.run(
        ["git", "rev-parse", "--verify", spec],
        cwd=cwd,
        capture_output=True,
        text=True,
        check=False,
    )
    if res.returncode != 0:
        return None
    sha = res.stdout.strip()
    return sha if sha and sha != ZERO_SHA else None


def _submodule_pin_at(repo: Path, ref: str, submodule: str) -> str | None:
    res = subprocess.run(
        ["git", "ls-tree", ref, submodule],
        cwd=repo,
        capture_output=True,
        text=True,
        check=False,
    )
    if res.returncode != 0:
        return None
    for line in res.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 4 and parts[1] == "commit":
            return parts[2]
    return None


def collect_changed_files(
    repo: Path,
    base_ref: str = "",
    before_sha: str = "",
    head_ref: str = "HEAD",
    submodule: str = "orknux-ui",
) -> list[str]:
    """Return changed paths in repo plus expanded submodule diff paths."""
    diff_range: str | None = None
    old_ref: str | None = None

    if base_ref:
        if _git_rev(repo, base_ref):
            diff_range = f"{base_ref}...{head_ref}"
            old_ref = base_ref
    elif before_sha and before_sha != ZERO_SHA and _git_rev(repo, before_sha):
        diff_range = f"{before_sha}..{head_ref}"
        old_ref = before_sha
    elif _git_rev(repo, f"{head_ref}~1"):
        diff_range = f"{head_ref}~1..{head_ref}"
        old_ref = f"{head_ref}~1"

    if not diff_range:
        return []

    paths = _git_lines(repo, ["diff", "--name-only", "-z", diff_range])
    seen = set(paths)
    out = list(paths)

    if submodule in seen and old_ref:
        old_pin = _submodule_pin_at(repo, old_ref, submodule)
        new_pin = _submodule_pin_at(repo, head_ref, submodule)
        sub_dir = repo / submodule
        if old_pin and new_pin and old_pin != new_pin and sub_dir.is_dir():
            sub_paths = _git_lines(
                sub_dir, ["diff", "--name-only", "-z", f"{old_pin}..{new_pin}"]
            )
            for rel in sub_paths:
                prefixed = f"{submodule}/{rel}"
                if prefixed not in seen:
                    seen.add(prefixed)
                    out.append(prefixed)

    return out


def _read_timings_file(path: Path) -> dict[str, float]:
    if not path.is_file():
        return {}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return {}
    if not isinstance(data, dict):
        return {}
    out: dict[str, float] = {}
    for key, val in data.items():
        if isinstance(key, str) and isinstance(val, (int, float)) and not isinstance(val, bool) and val > 0:
            out[key] = val
    return out


def merge_timings(base_path: Path | None, shard_paths: list[Path]) -> dict[str, float]:
    """Merge per-shard timings onto base_path without letting unchanged inherited entries clobber fresh updates."""
    base_map = _read_timings_file(base_path) if base_path is not None else {}
    merged = dict(base_map)
    for path in shard_paths:
        shard_map = _read_timings_file(path)
        for key, val in shard_map.items():
            if key not in base_map or val != base_map[key]:
                merged[key] = val
    return dict(sorted(merged.items()))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_changed = sub.add_parser("changed-files")
    p_changed.add_argument("--repo", type=Path, default=Path("."))
    p_changed.add_argument("--base-ref", default="")
    p_changed.add_argument("--before-sha", default="")
    p_changed.add_argument("--head-ref", default="HEAD")
    p_changed.add_argument("--submodule", default="orknux-ui")
    p_changed.add_argument("--output", type=Path, required=True)

    p_merge = sub.add_parser("merge-timings")
    p_merge.add_argument("--base", type=Path, default=None)
    p_merge.add_argument("--output", type=Path, required=True)
    p_merge.add_argument("shards", nargs="*", type=Path)

    args = parser.parse_args(argv)

    if args.cmd == "changed-files":
        paths = collect_changed_files(
            repo=args.repo.resolve(),
            base_ref=args.base_ref,
            before_sha=args.before_sha,
            head_ref=args.head_ref,
            submodule=args.submodule,
        )
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text("\n".join(paths) + ("\n" if paths else ""), encoding="utf-8")
        print(f"browser-plan-helpers: wrote {len(paths)} changed path(s) to {args.output}")
        return 0

    if args.cmd == "merge-timings":
        merged = merge_timings(args.base, args.shards)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(merged, indent=2) + "\n", encoding="utf-8")
        print(f"browser-plan-helpers: merged {len(merged)} timing(s) into {args.output}")
        return 0

    return 2


if __name__ == "__main__":
    raise SystemExit(main())
