#!/usr/bin/env bash
# Builds the Objective-C Metal bridge (JNI) into a .dylib.
# Usage: ./build-native.sh [output path]   (default: build/native/libmetalmc.dylib)
# Gradle runs this automatically (task :buildNative) before processResources.
set -euo pipefail
cd "$(dirname "$0")"

OUT="${1:-build/native/libmetalmc.dylib}"

# jni.h comes from any installed JDK (the JNI headers are stable across versions).
JDK="${JAVA_HOME:-$(/usr/libexec/java_home)}"
if [[ ! -f "$JDK/include/jni.h" ]]; then
  echo "build-native.sh: jni.h not found under $JDK/include (set JAVA_HOME to a JDK)" >&2
  exit 1
fi

mkdir -p "$(dirname "$OUT")"

clang -dynamiclib -fobjc-arc -O2 -arch arm64 -mmacosx-version-min=14.0 \
  -Wall -Wextra -Wno-unused-parameter -DGL_SILENCE_DEPRECATION \
  -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework Foundation -framework Metal -framework QuartzCore -framework IOSurface -framework OpenGL \
  -install_name @rpath/libmetalmc.dylib \
  -o "$OUT" \
  src/main/native/*.m

echo "build-native.sh: wrote $OUT"
