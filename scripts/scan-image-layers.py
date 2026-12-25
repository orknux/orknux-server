#!/usr/bin/env python3
"""Manifest-driven Docker image layer scanner (#109).

Reads `manifest.json` from a `docker save` archive, verifies every referenced
config and layer blob exists and decodes cleanly as a tar archive (failing hard
on missing or unreadable layers), and fails if a forbidden byte sentinel
appears in any config or layer file.
"""

from __future__ import annotations

import io
import json
import sys
import tarfile
from pathlib import Path


def scan_saved_image(image_tar: Path, sentinel: bytes) -> tuple[list[str], int]:
    """Scan every manifest-referenced config and layer in `image_tar`.

    Returns `(hits, layer_count)`. Raises `ValueError` if `manifest.json` is
    missing/empty or any referenced config/layer is missing or unreadable.
    """
    hits: list[str] = []
    layer_count = 0

    with tarfile.open(image_tar, "r:*") as outer:
        members_by_name = {
            m.name.lstrip("./"): m for m in outer.getmembers() if m.isfile()
        }

        def read_member(rel: str) -> bytes:
            key = rel.lstrip("./")
            member = members_by_name.get(key)
            if member is None:
                raise ValueError(f"referenced archive entry missing: {rel}")
            stream = outer.extractfile(member)
            if stream is None:
                raise ValueError(f"referenced archive entry unreadable: {rel}")
            return stream.read()

        manifest_raw = read_member("manifest.json")
        try:
            manifest = json.loads(manifest_raw.decode("utf-8"))
        except Exception as exc:
            raise ValueError(f"manifest.json is not valid JSON: {exc}") from exc

        if not isinstance(manifest, list) or not manifest:
            raise ValueError("manifest.json must be a non-empty list")

        for idx, entry in enumerate(manifest):
            if not isinstance(entry, dict):
                raise ValueError(f"manifest.json[{idx}] is not an object")

            config_rel = entry.get("Config")
            if not isinstance(config_rel, str) or not config_rel:
                raise ValueError(f"manifest.json[{idx}] missing Config")
            if sentinel in read_member(config_rel):
                hits.append(config_rel)

            layers = entry.get("Layers")
            if not isinstance(layers, list) or not layers:
                raise ValueError(f"manifest.json[{idx}] missing Layers")

            for layer_rel in layers:
                if not isinstance(layer_rel, str) or not layer_rel:
                    raise ValueError(f"manifest.json[{idx}] has invalid layer path: {layer_rel!r}")
                layer_bytes = read_member(layer_rel)
                layer_count += 1
                try:
                    with tarfile.open(fileobj=io.BytesIO(layer_bytes), mode="r:*") as layer_tf:
                        for lm in layer_tf.getmembers():
                            if not lm.isfile():
                                continue
                            lf = layer_tf.extractfile(lm)
                            if lf is None:
                                raise ValueError(f"unreadable file {lm.name} in layer {layer_rel}")
                            if sentinel in lf.read():
                                hits.append(f"{layer_rel}::{lm.name}")
                except (tarfile.TarError, EOFError, OSError) as exc:
                    raise ValueError(f"unreadable layer {layer_rel}: {exc}") from exc

    return hits, layer_count


def main(argv: list[str] | None = None) -> int:
    args = argv if argv is not None else sys.argv[1:]
    if len(args) != 2:
        print("Usage: scan-image-layers.py <image.tar> <sentinel>", file=sys.stderr)
        return 2
    image_tar = Path(args[0])
    sentinel = args[1].encode("utf-8")
    try:
        hits, layer_count = scan_saved_image(image_tar, sentinel)
    except ValueError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    if hits:
        print(f"FAIL: sentinel leaked into image layers: {hits}", file=sys.stderr)
        return 1
    print(f"PASS: sentinel absent across all {layer_count} decoded image layer(s) and config.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
