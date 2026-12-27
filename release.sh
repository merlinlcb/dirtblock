#!/usr/bin/env bash
# Builds and signs a Dirtblock release, then hands it to one home's running sync service, which
# sends it to every other home. Each home then updates itself in turn (see docs/updates.md).
#
#   ./release.sh "what changed"                  release through home A
#   ./release.sh "what changed" path/to/c.toml   release through another home you run
#   NO_SEND=1 ./release.sh                       build and pack only (the zip gets the same build)
#
# Needs: the release key (~/.config/dirtblock/release.key, made once with
# `dirtblock-sync release-key`), Java 25, Rust, and podman for the Windows build.
set -eu
cd "$(dirname "$0")"
NOTES=${1:-}
CONFIG=${2:-.test/sync1/a/c.toml}
export DIRTBLOCK_RELEASE_KEY=${DIRTBLOCK_RELEASE_KEY:-$HOME/.config/dirtblock/release.key}
export DIRTBLOCK_BUILD=${DIRTBLOCK_BUILD:-$(date -u +%y%m%d%H%M)}   # always grows: newer builds win
[ -f "$DIRTBLOCK_RELEASE_KEY" ] || { echo "no release key at $DIRTBLOCK_RELEASE_KEY"; exit 1; }
echo "== build $DIRTBLOCK_BUILD"

echo "-- plugin"
(cd plugin && JAVA_HOME=${JAVA_HOME:-/home/linuxbrew/.linuxbrew/opt/openjdk@25} ./gradlew -q build 2> /dev/null)
echo "-- sync (Linux)"
(cd sync && PATH=$HOME/.cargo/bin:$PATH cargo build -q --release)
echo "-- sync (Windows)"
podman run --rm -v ~/.cargo:/root/.cargo -v ~/.rustup:/root/.rustup -v "$PWD":/src \
  -v "$PWD/.test/wintarget":/tmp/wt -e CARGO_TARGET_DIR=/tmp/wt -e DIRTBLOCK_BUILD -w /src/sync \
  docker.io/library/debian:trixie bash -c "apt-get update -qq && apt-get install -y -qq gcc libc6-dev gcc-mingw-w64-x86-64 > /dev/null \
  && PATH=/root/.cargo/bin:\$PATH cargo build -q --release --target x86_64-pc-windows-gnu"

JAR=plugin/build/libs/dirtblock-0.1.0.jar
LIN=sync/target/release/dirtblock-sync
WIN=.test/wintarget/x86_64-pc-windows-gnu/release/dirtblock-sync.exe
[ "$($LIN build)" = "$DIRTBLOCK_BUILD" ] || { echo "the Linux program is not build $DIRTBLOCK_BUILD"; exit 1; }
./pack.sh

if [ -n "${NO_SEND:-}" ]; then
  echo "built and packed; not sent (NO_SEND)"
  exit 0
fi
$LIN release "$CONFIG" "$JAR" "$LIN" "$WIN" "$NOTES"
echo "The homes update one at a time; watch with: grep update: <home>/dirtblock-sync.log"
