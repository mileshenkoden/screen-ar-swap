#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_BIN="$ROOT_DIR/bin/screenar-server"
mkdir -p "$ROOT_DIR/bin"

echo "Compiling ScreenAR macOS Swift server -> $OUT_BIN"
swiftc -O \
  -framework AppKit \
  -framework QuartzCore \
  -framework CoreGraphics \
  -framework CoreImage \
  -framework CoreMedia \
  -framework CoreVideo \
  -framework ScreenCaptureKit \
  -framework VideoToolbox \
  -framework Network \
  "$ROOT_DIR/server/Sources/AprilTag25h9.swift" \
  "$ROOT_DIR/server/Sources/MarkerOverlay.swift" \
  "$ROOT_DIR/server/Sources/ScreenStreamer.swift" \
  "$ROOT_DIR/server/Sources/NetworkServer.swift" \
  "$ROOT_DIR/server/Sources/main.swift" \
  -o "$OUT_BIN"

chmod +x "$OUT_BIN"
echo "Done: $(ls -lh "$OUT_BIN")"
