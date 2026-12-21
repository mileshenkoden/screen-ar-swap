#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_BIN="$ROOT_DIR/bin/screenar-server"
APK_PATH="$ROOT_DIR/dist/ScreenAR.apk"

if [ ! -x "$SERVER_BIN" ]; then
  echo "Building macOS ScreenAR server..."
  bash "$ROOT_DIR/server/build.sh"
fi

if [ -f "$APK_PATH" ]; then
  exec "$SERVER_BIN" --apk "$APK_PATH" "$@"
else
  exec "$SERVER_BIN" "$@"
fi
