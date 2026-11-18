#!/usr/bin/env bash
# 编译候选重排器的原生前向（NEON / SSE）。
#
# 用法：
#   bash tools/native/build.sh [NDK 目录]
#
# NDK 默认在 tools-cache/ndk-download/android-ndk-r26b（本机没有的话先下载：
#   https://dl.google.com/android/repository/android-ndk-r26b-windows.zip
# 解压即可，不需要装到 android-sdk 里 —— 这里只用它的 clang，不走 Gradle 的
# externalNativeBuild，产物直接放进 app/src/main/jniLibs/<abi>/，由 Gradle 打包）。
#
# 产物：
#   app/src/main/jniLibs/arm64-v8a/libreranker.so    真机
#   app/src/main/jniLibs/x86_64/libreranker.so       Genymotion 模拟器
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
NDK="${1:-$ROOT/../tools-cache/ndk-download/android-ndk-r26b}"
BIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
SRC="$ROOT/tools/native/reranker.c"

if [ ! -x "$BIN/aarch64-linux-android21-clang" ]; then
  echo "找不到 NDK clang：$BIN" >&2
  echo "先下载并解压 android-ndk-r26b 到 $NDK" >&2
  exit 1
fi

mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a" "$ROOT/app/src/main/jniLibs/x86_64"

echo "== arm64-v8a =="
"$BIN/aarch64-linux-android21-clang" -shared -O3 -fPIC -o \
  "$ROOT/app/src/main/jniLibs/arm64-v8a/libreranker.so" "$SRC" -lm

echo "== x86_64 =="
"$BIN/x86_64-linux-android21-clang" -shared -O3 -fPIC -o \
  "$ROOT/app/src/main/jniLibs/x86_64/libreranker.so" "$SRC" -lm

ls -l "$ROOT/app/src/main/jniLibs/arm64-v8a/libreranker.so" \
      "$ROOT/app/src/main/jniLibs/x86_64/libreranker.so"
