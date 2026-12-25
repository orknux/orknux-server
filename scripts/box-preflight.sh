#!/usr/bin/env bash
# Preflight capability check for dev/test boxes (#109).
#
# Verifies the tools and fonts that agent tasks and verification suites rely on
# (git, curl, Java, fontconfig + DejaVu fonts, python3, and optionally Node/npm
# and an initialized orknux-ui submodule) so tasks fail fast with an actionable
# message instead of burning turns discovering environment gaps one by one.
set -euo pipefail

REPO_DIR=""
REQUIRE_UI=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --repo)
      REPO_DIR="${2:-}"
      shift 2
      ;;
    --with-ui)
      REQUIRE_UI=1
      shift
      ;;
    -h|--help)
      cat <<'EOF'
Usage: box-preflight.sh [--repo <path>] [--with-ui]

Checks required dev/test box capabilities:
  - git, curl, java, python3
  - fontconfig (fc-list) and DejaVu Sans (fonts-dejavu-core)
  - with --with-ui: node, npm
  - with --repo <path>: initialized orknux-ui submodule (<repo>/orknux-ui/package.json)
EOF
      exit 0
      ;;
    *)
      echo "box-preflight: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

missing=()

check_cmd() {
  local cmd="$1"
  local hint="$2"
  if ! command -v "$cmd" >/dev/null 2>&1; then
    missing+=("$cmd ($hint)")
  fi
}

check_cmd git "install git"
check_cmd curl "install curl"
check_cmd java "install JDK 25 (e.g. eclipse-temurin:25)"
check_cmd python3 "install python3"
check_cmd fc-list "install fontconfig"

if command -v fc-list >/dev/null 2>&1; then
  if ! fc-list : family 2>/dev/null | grep -qi "DejaVu"; then
    missing+=("DejaVu fonts (install fonts-dejavu-core)")
  fi
fi

if [ "$REQUIRE_UI" -eq 1 ]; then
  check_cmd node "install Node.js 22+"
  check_cmd npm "install npm"
fi

if [ -n "$REPO_DIR" ]; then
  if [ ! -f "$REPO_DIR/orknux-ui/package.json" ]; then
    missing+=("initialized orknux-ui submodule at $REPO_DIR/orknux-ui (run: git submodule update --init orknux-ui)")
  elif [ ! -f "$REPO_DIR/.gitmodules" ]; then
    missing+=(".gitmodules missing in $REPO_DIR (cannot verify pinned orknux-ui submodule revision)")
  elif ! git -C "$REPO_DIR" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    missing+=("git metadata missing in $REPO_DIR (cannot verify pinned orknux-ui submodule revision)")
  else
    sub_status="$(git -C "$REPO_DIR" submodule status orknux-ui 2>/dev/null || true)"
    case "$sub_status" in
      " "*)
        ;;
      -*)
        missing+=("orknux-ui submodule is uninitialized ($sub_status); run: git submodule update --init orknux-ui")
        ;;
      +*)
        missing+=("orknux-ui submodule does not match pinned revision ($sub_status); run: git submodule update --init orknux-ui")
        ;;
      U*)
        missing+=("orknux-ui submodule has merge conflicts ($sub_status)")
        ;;
      *)
        missing+=("could not verify orknux-ui submodule revision in $REPO_DIR")
        ;;
    esac
  fi
fi

if [ "${#missing[@]}" -gt 0 ]; then
  echo "box-preflight: FAIL - missing capabilities:" >&2
  for item in "${missing[@]}"; do
    echo "  - $item" >&2
  done
  exit 1
fi

echo "box-preflight: OK (git, curl, java, python3, fontconfig/DejaVu$([ "$REQUIRE_UI" -eq 1 ] && echo ', node, npm')$([ -n "$REPO_DIR" ] && echo ', orknux-ui submodule'))."
