#!/bin/sh
# 使い方: JAVA_HOME=… FORGE_DIR=… tools/phone-agent/memo/build.sh
# FORGE_DIR は Forge 1.20.1 サーバーを導入したフォルダ（型を参照するためだけに使い、中身は同梱しない）。
set -eu
cd "$(dirname "$0")"
OUT=$PWD/../../../app/src/main/assets/agent/phone-memo.jar
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
L=$FORGE_DIR/libraries; ASM=$L/org/ow2/asm
GAME=$(ls "$L"/net/minecraftforge/forge/1.20.1-*/*-server.jar):$(ls "$L"/net/minecraftforge/forge/1.20.1-*/*-universal.jar):$(ls "$L"/net/minecraft/server/1.20.1-*/*-srg.jar)
LIBS=$(find "$L" -name '*.jar' ! -path '*/net/minecraft/*' ! -path '*/net/minecraftforge/forge/*' | tr '\n' ':')
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 17 -proc:none -Xlint:-options -cp "$ASM/asm/9.6/asm-9.6.jar:$ASM/asm-tree/9.6/asm-tree-9.6.jar" -d "$T" patcher/tinymemo/*.java
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 17 -proc:none -nowarn -cp "$GAME:$LIBS" -d "$T/runtime" runtime/tinymemo/*.java
(cd "$T"; for j in asm asm-tree; do unzip -qo "$ASM/$j/9.6/$j-9.6.jar" 'org/*'; done)
cp guards.txt "$T/"
# 親クラスから順に読み込ませる
(cd "$T/runtime"; echo "tinymemo/Memo\$Stamp"; ls tinymemo/*.class | sed "s/\.class$//" | grep -vxF "tinymemo/Memo\$Stamp" | LC_ALL=C sort) > "$T/runtime.txt"
rm -f "$OUT"
"$JAVA_HOME/bin/jar" --create --no-manifest --date=2026-01-01T00:00:00Z --file "$OUT" -C "$T" .
ls -l "$OUT"
