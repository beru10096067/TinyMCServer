#!/bin/sh
# 使い方: ANDROID_NDK_HOME=… tools/playit/build.sh <作業用の空フォルダ>
# 要るもの: Rust（rustup target add aarch64-linux-android 済み）、NDK r27c、python3、xz
# 公式リリースの Linux 版は Android の名前解決を使えないため、同じソースを無改変で Android 向けにビルドする。
set -eu
REV=b898604f6858ac79cb9479e9e966ca6b403f021c # playit-agent 2.1.1
OUT=$(cd "$(dirname "$0")/../../app/src/main/assets/playit" && pwd)
HERE=$(cd "$(dirname "$0")" && pwd)
BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
cd "$1"
git init -q playit-agent
cd playit-agent
git fetch -q --depth 1 https://github.com/playit-cloud/playit-agent "$REV"
git checkout -q FETCH_HEAD
export CC_aarch64_linux_android="$BIN/aarch64-linux-android26-clang"
export AR_aarch64_linux_android="$BIN/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android"
export RUSTFLAGS="-C strip=symbols -C link-arg=-Wl,-z,max-page-size=16384"
cargo build --locked --release --target aarch64-linux-android -p playitd --bin playitd
xz -9e -c target/aarch64-linux-android/release/playitd > "$OUT/playitd.xz"
cargo metadata --locked --format-version 1 --filter-platform aarch64-linux-android > metadata.json
python3 -I "$HERE/licenses.py" metadata.json LICENSE.txt > "$OUT/LICENSES.txt"
ls -l "$OUT"
