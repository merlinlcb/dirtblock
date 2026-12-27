#!/usr/bin/env bash
# Starts this home: the Dirtblock sync service (in the background), then the Minecraft server.
cd "$(dirname "$0")" || exit 1
if [ ! -f paper.jar ]; then
  echo "paper.jar is missing from this folder. See HOW-TO-SET-UP.txt, step 2."
  exit 1
fi
chmod +x dirtblock-sync
running() { [ -f dirtblock-sync.pid ] && kill -0 "$(cat dirtblock-sync.pid)" 2> /dev/null; }
if ! running; then
  ./dirtblock-sync run dirtblock-sync.toml >> dirtblock-sync.log 2>&1 &
  echo $! > dirtblock-sync.pid
  sleep 1
  if ! running; then
    echo "The Dirtblock sync service did not start. The end of dirtblock-sync.log says why:"
    tail -5 dirtblock-sync.log
    exit 1
  fi
  echo "Dirtblock sync started (its log: dirtblock-sync.log)."
fi
while true; do
  java -Xmx4G -jar paper.jar --nogui
  # A Dirtblock update stops the server, swaps the files, then asks for a restart.
  for i in $(seq 120); do
    [ -f dirtblock-restart ] && break
    [ -f dirtblock-updating ] || break
    sleep 1
  done
  if [ -f dirtblock-restart ]; then
    rm -f dirtblock-restart
    echo "Restarting for a Dirtblock update."
    continue
  fi
  break
done
