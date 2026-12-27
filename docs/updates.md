# Updates (the release ring)

A new Dirtblock (the plugin, and the sync program for Linux and Windows) is released from one
home and installs itself at every home, one home at a time.

## Releasing

```sh
./release.sh "what changed"                 # through home A
./release.sh "what changed" path/to/c.toml  # through another home whose sync service you run
NO_SEND=1 ./release.sh                      # build and pack only
```

`release.sh` sets a build number from the time (`DIRTBLOCK_BUILD=yymmddHHMM`), builds the
plugin, the Linux program and the Windows program with it, packs `dist/dirtblock-home.zip`, then
runs `dirtblock-sync release <config> <plugin.jar> <linux> <windows> [notes]`. That signs the
release with the release key and leaves it in the home's `data_dir/release-inbox/`; the running
sync service takes it in within a few seconds and sends it to the others in the change log.

- The release key: `~/.config/dirtblock/release.key` (or `DIRTBLOCK_RELEASE_KEY`), made once with
  `dirtblock-sync release-key`, which prints its public half. Keep it off every other machine.
  The public half is built into the program (`RELEASE_KEY` in `sync/src/update.rs`); a test setup
  can trust another with `release_key = "<hex>"` in the sync settings.
- A release that is not signed with that key is dropped by every home, and so is one whose build
  is not newer than the newest release so far. `dirtblock-sync build` prints a program's build.
- Every home fetches all three files, so any home can serve them to the next.

## The ring

Homes go in host-list order (`/dirtblock hosts`). A home starts its turn when every home ahead of
it that is linked now has the build (and is not mid-update) or has given it up. A home that is off
updates when it is back. If the homes ahead have not finished in 30 minutes it goes anyway.
Each home reports its build, its last failed build and whether it is updating, every few seconds.

On its turn a home:

1. checks the new program runs here (`next-sync build` must print the release's build). If it
   does not, the build is skipped at this home and the ring moves on.
2. asks its server to restart. With nobody on, it stops at once; otherwise the players see
   "An update is ready: this server restarts in 5 minutes" (again at 1 minute and 10 seconds),
   and it stops early if everyone leaves.
3. once the server has stopped cleanly: keeps the old plugin and program in `data_dir/update/`,
   puts the new ones in place, starts a watcher (a copy of the old program, `data_dir/update/watcher`)
   and exits, freeing the change log and the ports. The watcher starts the new program, which must
   be up within 60 seconds, or the watcher puts the old one back.
4. the start script starts the server again (it waits while `dirtblock-updating` is in the
   server folder, and restarts when `dirtblock-restart` appears).
5. when the plugin says it is ready the update counts as done, the ops are told, and the next
   home goes.

If the new program does not come up, the server never becomes ready (its log goes quiet longer
than `startup_timeout_secs` after the update), or the game link drops before it is ready, the
home puts back the old plugin and program, restarts, and does not try that build again.
Only that home goes back; the ring moves on.

## Limits

- The server comes back by itself only with the start scripts from the zip of the first
  ring-capable build (they loop). An older script leaves it stopped; start it by hand.
- The first ring-capable build has to be installed by hand at each home (copy in the new zip's
  plugin, programs and start scripts).
- A server that hangs while starting, without ever linking, is not killed by the sync service.
- On Windows the old sync window stays open (showing that it exited) after the swap; the new
  program opens its own window.
- Home A's live server is not started by the pack's scripts, so it does not restart by itself.
