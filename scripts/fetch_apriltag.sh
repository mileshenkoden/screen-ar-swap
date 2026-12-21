#!/usr/bin/env bash
# Fetch the vendored AprilTag C core (BSD-2-Clause) into third_party/apriltag.
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="$ROOT_DIR/third_party/apriltag"
TAG="${APRILTAG_TAG:-v3.4.5}"
if [ -f "$DEST/apriltag.c" ]; then
  echo "AprilTag already present at $DEST — nothing to do."
  exit 0
fi
mkdir -p "$ROOT_DIR/third_party"
git clone --depth 1 --branch "$TAG" https://github.com/AprilRobotics/apriltag "$DEST"
echo "AprilTag $TAG ready at $DEST"
