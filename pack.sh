#!/usr/bin/env bash
# Builds dist/dirtblock-home.zip for a new home: plugin, sync service (Linux + Windows), settings
# template, start scripts and the setup guide. Needs the release builds:
#   sync:    cargo build --release, and the Windows .exe in .test/wintarget (see README "Build")
#   plugin:  ./gradlew build
set -eu
cd "$(dirname "$0")"
JAR=plugin/build/libs/dirtblock-0.1.0.jar
LIN=sync/target/release/dirtblock-sync
WIN=.test/wintarget/x86_64-pc-windows-gnu/release/dirtblock-sync.exe
for f in $JAR $LIN $WIN; do [ -f "$f" ] || { echo "missing $f"; exit 1; }; done
S=dist/dirtblock-home
[ -d "$S" ] && find "$S" -mindepth 1 -delete
mkdir -p "$S/plugins"
cp $JAR "$S/plugins/"
cp $LIN $WIN pack/dirtblock-sync.toml pack/start-windows.bat pack/start-linux.sh pack/server-icon.png pack/server.properties "$S/"
sed 's/$/\r/' pack/HOW-TO-SET-UP.txt > "$S/HOW-TO-SET-UP.txt"
chmod +x "$S/dirtblock-sync" "$S/start-linux.sh"
rm -f dist/dirtblock-home.zip
(cd dist && zip -qr -X dirtblock-home.zip dirtblock-home)
ls -la dist/dirtblock-home.zip
