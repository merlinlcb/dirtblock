# Dirtblock

One Minecraft world shared by several homes. Every home runs a full Paper server with the whole
world; a small sync service links the homes and passes each change along.

Built so far: movement, chat and block changes shared between homes (stage 1), catching up and
clashes (stage 2), plugins by host vote (stage 3), and chests, drops and player inventories
(stage 4). Players at other homes appear as Mannequins with their name and skin.

Items on the ground are shared too: a dropped item appears at every home, and whoever picks it up
first takes it. Two players grabbing the same item at the same moment can both keep it; that rare
duplicate is the price of no waiting.

**The world itself.** Blocks the world changes on its own at one home are shared too:
explosions, fire, melting and freezing, falling sand, endermen, trampled farmland and pistons.
Growth and spreading (crops, grass, vines) are not, since every home grows them itself. The day
clock and the weather are the same everywhere: sleeping or `/time` at any home moves the clock
for all, and each home steers its clock back if it drifts.

**Catching up.** Each sync service keeps every change in a log (`changes.log` in its
`data_dir`). A home that was away, whether its server, its sync service or its whole link was
down, is sent what it missed when it comes back. The game server records which changes it already
holds in `plugins/Dirtblock/applied.properties`, saved with the world. Changes it could not send
before stopping wait in `plugins/Dirtblock/unsent.bin` and go out on the next start. Old chat is
not shown again in a catch-up.

**Clashes.** When two homes change the same block without seeing each other's change (usually
during a split), every home settles it the same way, so all of them end up with the same world:

- The later change stays, by stamp (time, then a counter, then home id). The game server stamps
  its own changes and keeps each block's last stamp inside the chunk, so an older change that
  arrives late, twice or out of order never undoes a newer one.
- Both versions are saved in `plugins/Dirtblock/clashes.log`. `/dirtblock clashes` lists the
  latest; `/dirtblock restore <n> kept|lost` puts either version back at every home.
- A player whose placed block lost gets the block back (on their next join if they are offline).
- If two homes broke the same block, the earlier break's drop counts and the later one is
  removed, unless it was already picked up; then both keep it and the server log says so.
- A change that took a week or more to arrive (a long split) is flagged for a host vote and ops
  are told. Host voting is not built yet (stage 3), so the later change stays meanwhile.

**Chunk checks.** Homes also compare chunks now and then: the chunks around their players, in
turn, and any chunk changed here about three seconds after the change. Each check carries a short
hash of every 16-block section. Where the hashes differ, the two homes swap those sections and
keep the later version of each block, by stamp. A block with no stamp counts as the earliest, and
when both stamps are equal the home whose id sorts first wins. Both homes end the same after one
exchange. Properties that every home changes by itself (crop age, redstone power, lit, leaf
distance and others, set in `check-ignore-properties`) are left out. Every block mended is
written to `plugins/Dirtblock/repairs.log`. Each line there is a change the server did not catch
at the time, so the log shows which gaps to close. `/dirtblock check` checks the chunk you stand
in and prints the counts.

**Player counts.** The server list counts and names the players at every home. The tab list's
footer shows who is playing at the other homes.

## Parts

- `sync/`: the sync service (Rust, iroh). It connects to other homes by public key, with a relay
  when a direct link fails, and talks to its own Paper server on `127.0.0.1`.
- `plugin/`: the Paper plugin (Java 25, Paper 26.3).
- `proto/dirtblock.proto`: the frames both sides use.

## Build

```sh
cd sync && cargo build --release          # sync/target/release/dirtblock-sync
cd plugin && ./gradlew build              # plugin/build/libs/dirtblock-0.1.0.jar (needs JDK 25)
```

## Run one home

1. Paper 26.3 with `online-mode=true` and the plugin in `plugins/`. Every home needs the same
   world, so start from a copy of it.
2. Make a `dirtblock-sync.toml`:

   ```toml
   home_id = "idaho"            # A short name for this home
   data_dir = "dirtblock-data"  # Holds secret.key; keep it private
   local_port = 25580           # Must match sync-port in plugins/Dirtblock/config.yml
   peers = ["<public key of each other home>"]
   # Optional:
   # iroh_port = 40001                         # Fixed UDP port, for a firewall rule
   # direct = ["<key>@203.0.113.5:40001"]      # Known address of a home
   # use_relays = false                        # LAN only
   ```

3. `dirtblock-sync id` prints this home's public key; give it to the other homes for their
   `peers` lists.
4. Start `dirtblock-sync run`, then the Paper server. Either can start first; they reconnect.

`/dirtblock status` shows whether the server is linked and who is playing at other homes.
`/dirtblock getblock|setblock|drop|say` are test helpers.

## Plugins by vote

Every home runs the same extra plugins. A plugin goes in or out only by a vote of the hosts.

- Put the jar in `plugins/Dirtblock/propose/` and run `/dirtblock propose <file.jar>` (an op).
  Add `noshare` to keep the file off the network: each home then supplies its own copy with the
  same hash. An optional `<file.jar>.config.yml` next to it is installed as the plugin's config.
- `/dirtblock propose remove <name>` proposes taking one out.
- `/dirtblock vote <id> yes|no` votes for this home. `/dirtblock plugins` lists proposals and
  what is installed here. `/dirtblock plugins retry <id>` tries again a plugin that crashed here.
- From the console add `as <player>`, naming an op.
- A proposal passes with a yes from a majority of homes (this home plus its `peers`), cast by at
  least two different opped players, within 7 days. The proposing home votes yes. A later vote
  from a home replaces its earlier one.
- Proposals and votes are signed with the home's key, travel in the change log and are counted
  the same way at every home. A forged or altered one is dropped.
- Files come from any home that has them and are checked against the proposal's SHA-256; a
  home that sends an altered copy is skipped.
- To install, set `game_dir` in `dirtblock-sync.toml` to the Paper server's folder. Approved
  plugins are installed when the server stops cleanly, as `plugins/voted-<name>-<hash>.jar`;
  any other `voted-*.jar` is removed, and altered ones are put back when the sync service starts.
- If the server crashes while starting, or within 10 minutes of starting, after a change, the
  sync service puts back the previous plugins and tells the ops. Only that home goes back.
  `startup_timeout_secs` (default 300) is how long a start may stay quiet before it counts as
  failed. `skip_plugins = ["Name"]` leaves a plugin out at this home.

## Chests, drops and inventories

**Containers.** Chests, barrels, furnaces, hoppers and every other block that holds items are
shared. A change at one home goes out as the slots that changed. Other homes apply it as "take
this many out, put this many in", not as "make it look like this", so two players using the same
chest at two homes both get their way.

- **Two players take the same items.** The take with the later stamp loses. Its home takes the
  copy back from that player if they still have it; if they don't (or are offline), both keep it.
  Either way the case is written to `plugins/Dirtblock/dupes.log`.
- **Two players fill the same space.** The earlier put stays. Items from the later put that no
  longer fit go back to the player who put them in, or drop on top of the container.
- **A chest broken at another home** is removed here without spilling: the home where it was
  broken shares its own drops.
- **Chunk checks** also compare container contents (once a container has been left alone for 15
  seconds) and copy the later version where they differ. Copying can make or lose items, and the
  difference is logged as `kept` or `lost` in `dupes.log`.

**`dupes.log`** has one tab-separated line per case: time (ms), outcome (`removed`, `kept`,
`returned`, `dropped`, `lost`), count, item, where, who, and what happened. `/dirtblock dupes`
shows the latest.

**Players.** A player's home controls their position, health and inventory. Every home keeps the
newest save of every player (inventory, ender chest, health, food, XP, effects, position), so a
player can join any home if theirs is down and carry on with what they had. A player can be
online at only one home at a time; a second login elsewhere is refused.

**Crashes.** Nothing is lost when a game server or sync service is killed:

- The game server keeps each change until its sync service confirms it was stored, and sends it
  again after reconnecting. The sync service skips a change it already has.
- Each container records, in its own saved data, the newest change from each home it holds. After
  a crash, changes that never reached the disk are made again, and changes that did are skipped.
  `applied.properties` is written one save behind for this reason.
- After a crash the sync service sends the server its own recent changes again, in the order
  they were made.

`.test/e2e/items.sh <cycles>` runs two homes, moves items around six chests at both at once and
kills game servers and sync services at random. It checks that both homes end with the same
chests and that every item gained or lost is in `dupes.log`.

**Upgrade the game plugin and the sync service together.** The sync service drops fields it does
not know, so an older one would silently strip new kinds of change.

## Not built yet

- Host votes on long-split clashes (flagged and logged today; the later change stays).
- Clash numbers are per home, and a clash may be logged more than once at one home when the other
  side changed the block several times.
- The change log grows forever (no snapshots or trimming yet).
- Sign text and other block contents that are not items, mobs, redstone wiring and fluids that flow on their own.
- Items inside entities (donkeys, minecart chests, item frames) are not shared.
- A copy taken back from a player who went offline is logged as kept, not removed.
- `dupes.log` over-reports: a take that found the items already gone is logged as kept even when
  no copy was made.
- The record of recent takes lives in memory, so a clash that settles after a crash is logged as
  kept rather than taken back.
- Crops and grass grow separately at each home, so farms can drift apart.
- Shared items don't merge into stacks on the ground.
- Remote players are not tab-list entries (they are named in its footer), and they can't be hit.
- Remote players show only in loaded chunks (near someone at this home).
