#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="$ROOT_DIR/android"
DIST_DIR="$ROOT_DIR/dist"
GRADLE_VER="8.10.2"
GRADLE_CACHE="$ROOT_DIR/.tools/gradle-$GRADLE_VER"

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

# 1. Release signing: read android/keystore.properties (gitignored); generate a local keystore if missing.
PROPS="$ANDROID_DIR/keystore.properties"
if [ ! -f "$PROPS" ]; then
  if [ -n "${SCREENAR_KEYSTORE_PASSWORD:-}" ]; then
    SP="$SCREENAR_KEYSTORE_PASSWORD"
  else
    SP="$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 24)"
  fi
  echo "Generating local release keystore + $PROPS (gitignored)"
  keytool -genkeypair -keystore "$ANDROID_DIR/screenar-release.jks" \
    -storepass "$SP" -keypass "$SP" -alias screenar \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=ScreenAR, OU=App, O=ScreenAR, L=Kyiv, C=UA"
  printf 'storeFile=screenar-release.jks\nstorePassword=%s\nkeyAlias=screenar\nkeyPassword=%s\n' "$SP" "$SP" > "$PROPS"
  chmod 600 "$PROPS"
fi

# 2. Ensure local Gradle distribution exists (no global install needed)
if [ ! -x "$GRADLE_CACHE/bin/gradle" ]; then
  mkdir -p "$ROOT_DIR/.tools"
  ZIP_PATH="$ROOT_DIR/.tools/gradle-$GRADLE_VER-bin.zip"
  echo "Downloading Gradle $GRADLE_VER..."
  curl -fL "https://services.gradle.org/distributions/gradle-$GRADLE_VER-bin.zip" -o "$ZIP_PATH"
  unzip -q "$ZIP_PATH" -d "$ROOT_DIR/.tools"
  rm -f "$ZIP_PATH"
fi

# 3. Compile native C AprilTag JNI + Kotlin + OpenGL ES 3.0 -> Signed Release APK
echo "Building signed ScreenAR.apk..."
(cd "$ANDROID_DIR" && "$GRADLE_CACHE/bin/gradle" --no-daemon assembleRelease)

mkdir -p "$DIST_DIR"
cp "$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk" "$DIST_DIR/ScreenAR.apk"
echo "SUCCESS! Signed APK ready at: $DIST_DIR/ScreenAR.apk"
ls -lh "$DIST_DIR/ScreenAR.apk"
