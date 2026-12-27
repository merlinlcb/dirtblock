#!/usr/bin/env bash
# Builds dist/dirtblock-home-linux.zip and dist/dirtblock-home-windows.zip for a new home: plugin, sync service (Linux + Windows), settings
# template, start scripts and the setup guide. Needs the release builds:
#   sync:    cargo build --release, and the Windows .exe in .test/wintarget (see README "Build")
#   plugin:  ./gradlew build
set -eu
cd "$(dirname "$0")"
JAR=plugin/build/libs/dirtblock-0.1.0.jar
LIN=sync/target/release/dirtblock-sync
WIN=.test/wintarget/x86_64-pc-windows-gnu/release/dirtblock-sync.exe
for f in $JAR $LIN $WIN; do [ -f "$f" ] || { echo "missing $f"; exit 1; }; done
# One zip per system (each small enough for a free Discord upload): the same files, one sync program.
pack() { # name, sync program, start script
  local S=dist/$1/dirtblock-home # each zip holds a folder called dirtblock-home
  [ -d "dist/$1" ] && find "dist/$1" -mindepth 1 -delete
  mkdir -p "$S/plugins"
  cp $JAR "$S/plugins/"
  cp "$2" "$3" pack/dirtblock-sync.toml pack/server-icon.png pack/server.properties "$S/"
  sed 's/$/\r/' pack/HOW-TO-SET-UP.txt > "$S/HOW-TO-SET-UP.txt"
  rm -f "dist/$1.zip"
  (cd "dist/$1" && zip -qr -X "../$1.zip" dirtblock-home)
  ls -la "dist/$1.zip"
}
chmod +x $LIN pack/start-linux.sh
pack dirtblock-home-linux $LIN pack/start-linux.sh
pack dirtblock-home-windows $WIN pack/start-windows.bat
