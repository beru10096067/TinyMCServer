#!/bin/sh
# 使い方: ANDROID_NDK_HOME=… JAVA_HOME=… tools/phone-agent/build.sh
# JAVA_HOME は jvmti.h のためだけに使う（JDK 17 以降）。
set -eu
cd "$(dirname "$0")"
OUT=../../app/src/main/assets/agent/libphone-agent.so
"$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/linux-x86_64/bin/clang --target=aarch64-linux-android26 \
    -O2 -Wall -Wextra -Werror -shared -fPIC -s \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -Wl,-soname,libphone-agent.so -Wl,-z,max-page-size=16384 \
    -o "$OUT" phone-agent.c tuner.c memo.c
ls -l "$OUT"
