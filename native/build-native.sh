#!/bin/bash
# Builds libdictate.so and copies it, with the whisper.cpp libraries it needs, into app/lib/arm64-v8a (those files are committed,
# so the app itself builds without this step).
#   bash native/build-native.sh        run in WSL, needs docker
# Needs a whisper.cpp tree already built for Android with the Hexagon backend and installed to <tree>/pkg-android:
#   WHISPER_TREE   default ~/mobileai/whisper/whisper.cpp
# (whisper.cpp 45acbba + the "KV caches on the CPU" patch, cmake -DGGML_HEXAGON=ON -DGGML_OPENMP=OFF, in the container below.)
set -euo pipefail
HERE=$(cd "$(dirname "$0")/.." && pwd)
TREE=${WHISPER_TREE:-$HOME/mobileai/whisper/whisper.cpp}
OUT=$HERE/app/lib/arm64-v8a
mkdir -p "$OUT" "$TREE/dictate-jni"
cp "$HERE/native/dictate_jni.c" "$TREE/dictate-jni/"
docker run --rm --volume "$TREE:/workspace" --workdir /workspace --platform linux/amd64 -u "$(id -u):$(id -g)" \
  ghcr.io/snapdragon-toolchain/arm64-android:v0.8 bash -c '
  B=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin
  $B/aarch64-linux-android31-clang -shared -fPIC -O2 -Wall -Ipkg-android/include -o dictate-jni/libdictate.so dictate-jni/dictate_jni.c \
    -Wl,-soname,libdictate.so -Lpkg-android/lib -lwhisper -lggml -lggml-base -llog &&
  for f in libwhisper libggml libggml-base libggml-cpu libggml-hexagon; do $B/llvm-strip --strip-unneeded -o dictate-jni/$f.so pkg-android/lib/$f.so || exit 1; done &&
  $B/llvm-strip --strip-unneeded dictate-jni/libdictate.so'
cp "$TREE"/dictate-jni/*.so "$OUT/"
cp "$TREE/pkg-android/lib/libggml-htp-v73.so" "$OUT/"      # the part that runs on the NPU itself (Snapdragon 8 Gen 2)
ls -la "$OUT"
