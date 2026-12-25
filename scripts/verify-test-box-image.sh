#!/usr/bin/env bash
# Verifies Dockerfile.test-box (#109):
#   1. Builds cleanly from a checkout with an initialized orknux-ui submodule.
#   2. Strips the builder's .git/config (tested with a harmless sentinel in
#      both the root and submodule git configs) from EVERY layer of the final
#      image.
#   3. Passes /usr/local/bin/box-preflight --with-ui --repo /workspace inside
#      a fresh container.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SENTINEL="SENTINEL_BUILDER_GIT_CONFIG_SECRET_109"
IMAGE_TAG="orknux-test-box:verify-$$"
TMPDIR_WORK="$(mktemp -d)"

cleanup() {
  rm -rf "$TMPDIR_WORK"
  docker rmi -f "$IMAGE_TAG" >/dev/null 2>&1 || true
}
trap cleanup EXIT

git init -q "$TMPDIR_WORK/ui-src"
printf '{"name":"orknux-ui"}\n' > "$TMPDIR_WORK/ui-src/package.json"
git -C "$TMPDIR_WORK/ui-src" add .
git -C "$TMPDIR_WORK/ui-src" -c user.name=Test -c user.email=test@orknux.invalid commit -qm "ui init"

git init -q "$TMPDIR_WORK/ctx"
cp "$ROOT_DIR/Dockerfile.test-box" "$ROOT_DIR/Dockerfile.test-box.dockerignore" "$TMPDIR_WORK/ctx/"
mkdir -p "$TMPDIR_WORK/ctx/scripts"
cp "$ROOT_DIR/scripts/box-preflight.sh" "$TMPDIR_WORK/ctx/scripts/"
git -C "$TMPDIR_WORK/ctx" -c protocol.file.allow=always submodule add -q "$TMPDIR_WORK/ui-src" orknux-ui
git -C "$TMPDIR_WORK/ctx" add .
git -C "$TMPDIR_WORK/ctx" -c user.name=Test -c user.email=test@orknux.invalid commit -qm "ctx init"

# Plant harmless sentinels in both builder git configs.
git -C "$TMPDIR_WORK/ctx" config http.extraheader "AUTHORIZATION: bearer ${SENTINEL}_ROOT"
git -C "$TMPDIR_WORK/ctx/orknux-ui" config http.extraheader "AUTHORIZATION: bearer ${SENTINEL}_SUB"

docker build -f "$TMPDIR_WORK/ctx/Dockerfile.test-box" -t "$IMAGE_TAG" "$TMPDIR_WORK/ctx"

# Run preflight inside a fresh container.
docker run --rm "$IMAGE_TAG" /usr/local/bin/box-preflight --with-ui --repo /workspace

# Export the final image and scan every manifest-referenced layer and config.
IMAGE_TAR="$TMPDIR_WORK/image.tar"
docker save -o "$IMAGE_TAR" "$IMAGE_TAG"
python3 "$ROOT_DIR/scripts/scan-image-layers.py" "$IMAGE_TAR" "$SENTINEL"
