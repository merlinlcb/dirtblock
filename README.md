# Dirtblock

One Minecraft world shared by several homes. Every home runs a full Paper server with the whole
world; a small sync service links the homes and passes each change along.

Built so far: movement, chat and block changes shared between homes (stage 1), catching up and
clashes (stage 2), plugins by host vote (stage 3), chests, drops and player inventories
(stage 4), mobs, crops, machines and combat (stage 5), and growing to many homes (stage 6).
Players at other homes appear as Mannequins with their name and skin.

Items on the ground are shared too: a dropped item appears at every home, and whoever picks it up
first takes it. Two players grabbing the same item at the same moment can both keep it; that rare
duplicate is the price of no waiting.

**The world itself.** Blocks the world changes on its own at one home are shared too:
explosions, fire, melting and freezing, falling sand, endermen, trampled farmland and pistons.
Growth and spreading (crops, grass, vines) run at one home per chunk and are shared from there
(see "Mobs, crops and machines"). The day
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
- If the older of the two changes is a week or more old (both sides of a long split changed the
  block), the clash is flagged for the hosts and ops are told. The later change stays meanwhile.
  `/dirtblock restore <n> lost` on a flagged clash does not put the block back at once: it
  proposes it, and the hosts vote with `/dirtblock vote <id> yes|no` (a majority of hosts within
  7 days; one opped player is enough). When it passes, the home that proposed it puts the block
  back, but only if nothing has changed that block since the proposal; otherwise the newer change
  stays. Clashes from shorter splits still restore at once.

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

**Nightly check.** Each home notes every chunk it changes (in
`plugins/Dirtblock/nightly-chunks.txt`, kept across restarts). Every night at `nightly-check-at`
(local time, 04:00 by default) it checks each of those chunks with the other homes in the same
way, loading them if they are unloaded, `nightly-checks-per-second` at a time (4 by default),
and then starts a fresh list. Since every home sweeps the chunks it changed, together they cover
every chunk changed that day, even ones nobody is near. A home that was off at check time runs
the check when it next starts, once per night. `/dirtblock nightly` runs it at once; `/dirtblock
status` shows how many chunks are noted and when it last ran.

**Backups.** Every home is a full copy, but a griefed area is copied to every home too, so the
other homes are not a backup. Each home makes its own: every night at `backup-at` (04:30 by
default, after the nightly check) Dirtblock saves the worlds, pauses saving, zips the world
folders and `plugins/Dirtblock` into `backup-dir` (`backups/` beside the worlds) off the main
thread, and resumes saving. The newest `backup-keep` (7) zips are kept; a home that was off at
backup time makes one when it next starts. `/dirtblock backup` makes one now, and `/dirtblock
status` shows the last result. To restore a home whose disk was lost, stop the server and unzip
a backup into the server folder: the sync service then sends it every change made since the
backup (griefing included, since that is shared like any change), and the chunk checks mend the
rest.

To undo griefing, use `/dirtblock rollback <backup> <radius> [x z [world]]` instead (a player
leaves out x z to use where they stand; `<backup>` is `latest`, a file name, or part of one such
as a date). It reads that square, up to 64 blocks out and the full height, from the backup's
region files and puts back every block that differs, as new changes made here, so every home
gets them. Blocks only: chest contents and sign text are not put back. Natural changes since the
backup (grass gone to dirt under a block, crops grown) are put back too. `/dirtblock rollback`
alone lists the backups. The sync service's data folder (its key, which is the home's address, and the change log)
is not in the zip: copy its `data_dir` somewhere safe once, and again after joining.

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
   peers = ["<public key of each other home>"]   # Only the first host list; see below
   # Optional:
   # announce = ["203.0.113.5:40001"]          # Addresses other homes can reach this one at
   # iroh_port = 40001                         # Fixed UDP port, for a firewall rule
   # direct = ["<key>@203.0.113.5:40001"]      # Known address of a home
   # use_relays = false                        # LAN only
   # pause_after_secs = 20                     # Silence before checking the internet
   # internet_check = ["1.1.1.1:443"]          # Addresses that prove the internet works
   ```

3. `dirtblock-sync id` prints this home's public key. For the homes that start the world
   together, list each other's keys in `peers`. A home added later joins with an invite instead
   (see "Hosts and invites").
4. Start `dirtblock-sync run`, then the Paper server. Either can start first; they reconnect.

`/dirtblock status` shows whether the server is linked and who is playing at other homes.
`/dirtblock getblock|setblock|drop|say` are test helpers.

## Hosts and invites

The hosts are the homes that share the world. The host list is signed and versioned, and kept in
`data_dir/hosts.pb`. On first start it is made from `peers`; after that `peers` is ignored and the
list changes only by a vote of the hosts.

- `/dirtblock invite` (an op; from the console add `as <player>`) makes a one-use code, good for
  24 hours. It names this home and up to two other linked hosts, with their addresses from
  `announce`, so the new home knows where to call. The code is up to about 200 letters; click
  the "Join code" line in chat to copy it.
- The new home is set up as in "Run one home" with an empty `peers` and the same world, then runs
  `/dirtblock join <code>` on its console. It asks the hosts in the code; they check the invite
  and propose a host list with the new home added. The inviting home votes yes by itself.
- The other hosts vote with `/dirtblock vote <id> yes|no`. Once more than half of the hosts say
  yes, the new home gets the whole host history, links to every host and catches up on the
  world.
- `/dirtblock unhost <home>` proposes a list without that home; it needs the same majority. A
  removed home is cut off by the others. A home cannot remove itself.
- `/dirtblock hosts` lists the hosts (this home, linked, not linked), open proposals, and a join
  that is waiting.
- A host backs one new list at a time: to back another, vote no on the first. The first list to
  reach a majority wins; the rest lapse. Votes are counted in stamp order, so every home that has
  the same votes gets the same result.
- An invite is refused if it is unknown, expired, already used by another home, or made by a home
  that was not a host, and if the new home's `home_id` is already taken. The refusal says which;
  for one that asking again will not fix, the new home stops and says so.
- Plugin votes count the hosts at the time of each vote. If a host list change reaches a home
  after votes that came after it, the plugin counts are redone, and an approval that no longer
  holds is withdrawn with a notice (before it was installed, it is not installed).

## Plugins by vote

Every home runs the same extra plugins. A plugin goes in or out only by a vote of the hosts.

- Put the jar in `plugins/Dirtblock/propose/` and run `/dirtblock propose <file.jar>` (an op).
  Add `noshare` to keep the file off the network: each home then supplies its own copy with the
  same hash. An optional `<file.jar>.config.yml` next to it is installed as the plugin's config.
- `/dirtblock propose remove <name>` proposes taking one out.
- `/dirtblock vote <id> yes|no` votes for this home. `/dirtblock plugins` lists proposals and
  what is installed here. `/dirtblock plugins retry <id>` tries again a plugin that crashed here.
- From the console add `as <player>`, naming an op.
- A proposal passes with a yes from a majority of hosts (see "Hosts and invites"), cast by at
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

**Block data.** Banner patterns, skull owners, spawner settings, beacon effects, lectern pages,
bees, campfire food, and the names and locks of containers travel with the block when it is
placed, and on their own when a player changes them (right-click, or closing the block's
screen). Container items and sign text are not part of it: they have their own changes. The
data is read and written through the server's own block-entity state (by reflection), so a new
Paper version may need a look; if it fails, only the block itself is shared and a warning is logged.

**Signs.** A sign's words, colour, glow and wax, on both sides, are shared the tick after a player
writes on it or uses dye, glow ink, an ink sac or honeycomb on it. The whole sign is sent each
time; the newest stamp wins (each sign keeps the stamp of its text, so this holds across restarts),
and words that arrive after the sign was broken are dropped. `/dirtblock status` counts them.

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

## Mobs, crops and machines

**Who runs a chunk.** Each chunk is run by the home of the nearest player (within 192 blocks).
That home runs its mobs, crops and machines; every other home copies the result. Every home works
this out from the player positions it already has, so there is no vote. Control moves only when
another player is at least 16 blocks closer, so it doesn't flip back and forth. With nobody near,
the live home whose id sorts first runs the chunk. A home that goes quiet for 10 seconds (crashed,
or its link dropped) is left out, and the next nearest home continues from the last state it
received. `/dirtblock runner <cx> <cz>` shows who runs a chunk.

**Mobs.** Other homes hold frozen copies with the same id (no AI, no damage, no drops) that follow
the runner: position, look and health several times a second, and the whole mob now and then. A
mob that walks into a chunk another home runs is handed over whole. A mob that died, or that the
runner no longer has, is removed at the others. Mobs that spawn at a home that doesn't run their
chunk are handed to the runner rather than kept. A home that just took over a chunk, or just
loaded it, waits about three seconds before its mobs move, so it does not act on stale copies.
`/dirtblock mobs` lists the mobs near anchors and players.

**Combat.** Hits are decided by the target's home: a player's own home, or the home running the
mob. The attacker sees the hurt flash at once; damage, knockback, drops and death come from the
deciding home a moment later. A mob hit by a player at another home fights back at that player's
mannequin, and the damage reaches the player through their home.

**Crops and machines.** Growth, spreading, leaf decay, farmland drying, ice and snow, fire spread,
pistons, dispensers, hoppers, furnaces, brewing stands and crafters run only at the chunk's
runner. Other homes cancel them and copy the blocks and container contents that result, so a farm
or a hopper chain gives the same result everywhere and nothing is moved twice. Bonemeal and other
things a player does always happen at that player's home.

`.test/e2e/mobs.sh` runs two homes with anchors (fake players) and checks: copies follow the
runner, a mob spawned at the other home is handed over, control moves to the closer player, a hit
from the other home kills a mob there, crops grow at one home and match, a hopper chain moves 40
items once, and killing the home that runs the farm lets the other carry on (and the first, back
from its save, doesn't bring killed mobs back).

## Many homes

Every home connects straight to every other home it knows (`peers` in `dirtblock-sync.toml`).
Homes that are offline are tried again in the background, so a home can stop and start at any
time without the others doing anything.

- **No change is sent twice over the same path.** Each sync service tells its peers which homes
  it is linked to. A change from home X is passed on only to peers that are *not* linked to X
  themselves, so with everyone linked each change crosses the network once per home, not once per
  pair of homes.
- **Every 5 seconds each pair of homes compares what it holds** (the newest change from each home
  with nothing missing below it). Anything one side lacks is sent. This repairs gaps left while
  links came and went.
- Positions, looks and other live frames go only over direct links; they are not passed on.
- A sync service locks its `changes.log`, so a second copy started on the same `data_dir` stops
  with an error instead of numbering different changes the same.

`dirtblock-sync have [config]` (with that sync service stopped) prints the newest change held
from each home. `/dirtblock perf` prints tick time and how long changes take to be stored and to
arrive from other homes, since the last call. `/dirtblock hash x1 y1 z1 x2 y2 z2` prints a
checksum of the blocks in a box, to compare homes.

`.test/e2e/stage6.sh RUN` runs five real homes (Paper and sync service each) building in one
area, then starts 20 more homes one every 3 seconds (`simhome`: a sync service with a fake game
that walks and builds), then stops and restarts random homes, game servers and sync services for
150 seconds. It checks that the five real worlds match block for block, that all 25 sync services
end up holding exactly the same changes, and that players' own changes are stored and ticks run
as fast at 25 homes as at 5. Results are in `.test/s6/RUN/`. `GROW`, `STEADY`, `CHURN` and
`RATE` (block changes a second per fake home) can be set in the environment.

On one desktop, a run with the defaults (32 drop-outs in 150 seconds) measured: players' own
changes stored in 4 ms or less (p95) at 5 homes, at 25 and after the drop-outs; changes from other
homes arriving in about 50 ms (p95); ticks under 1 ms throughout; all five worlds and all 25 change
logs identical at the end.

## Maintenance mode

Each home hears from the others every few seconds. If a home hears from none of them for
`pause_after_secs` (default 20), it checks its own internet by connecting to the addresses in
`internet_check` (default: four public DNS servers on port 443):

| Other homes        | Own internet | What the home does                                        |
|--------------------|--------------|-----------------------------------------------------------|
| at least one heard | any          | plays normally                                            |
| none               | down         | freezes the world (maintenance mode)                      |
| none               | working      | plays on (the others are probably down) and warns ops     |
| all shut down      | any          | plays on alone; a home that stops normally tells the rest |

While frozen, ticks stop, a red bar says the connection is lost, and players can look around and
chat locally but cannot move, build, fight or use items. New players are turned away with a
maintenance message. Once a link is back, the home waits until that home has sent everything it
missed, then unfreezes by itself. `/dirtblock maintenance` shows the state, and so does
`/dirtblock status`.

A home that stops normally (`Ctrl-C` or `kill`, not `kill -9`) says goodbye to the others first.

### Clocks

Each home tells the others its clock every few seconds. A home whose clock is more than a minute
off from the middle of the others is told so, and the others name it; with only two homes, both
hear that one of them is wrong. Copies still match with a wrong clock (every home orders changes
by the same stamps), but the home with the fast clock wins clashes it should lose. Set every
host to network time.

`dirtblock-sync blocks c.toml` prints the block count and a digest of the blocks the change log
settles to; homes holding the same world print the same line (stop the service first).

`test_hooks = true` in `c.toml` enables `/dirtblock netcut on|off` at the console, which cuts
this home's links to look like a lost connection, and `clock_offset_ms` shifts its clock.
Leave it off on real homes.

## Player homes and protected areas

The first home a player joins becomes their home. That home records the account UUID, signs the
record and shares it. If two homes register the same new player during a split, the earlier record
wins. `/dirtblock homeof <player>` shows a player's home.

**Moving home.** A player types `/reregister` to move to the server they are on, or
`/reregister <home>` to name another. The game shows the old and new home and asks them to confirm.
The new home's ops then see the request and answer with `/dirtblock accept <player>` or
`/dirtblock decline <player>`. The request lasts 30 minutes. The new home must be reachable; the old
one can be off. Of two moves made during a split, the later one wins.

**Claiming an area.** An op runs `/dirtblock claim <radius>` to claim the square around where they
stand. The radius is at most 128 blocks and the area covers the full height. From the console, use
`claim <radius> <x> <z> [world]`. A home has one area, so a new claim replaces the old one.
A claim that overlaps another home's area is refused. If two overlapping claims are made during a
split, the earlier one wins. Other commands:

- `/dirtblock unclaim` releases the area.
- `/dirtblock areas` lists every area and its state.
- An area is released when its home stops being a host (`/dirtblock unhost`).

**When the owner is out of reach**, each home decides from its own links whether to seal the area;
no vote is needed. The owner's own server never seals it.

| Time | What happens at the other homes |
|---|---|
| At once (link gone, or not yet caught up) | Sealed: players from other homes cannot build, break, open, hit or drop anything inside. Water, lava, fire, growth, pistons, hoppers, dispensers, redstone and explosions stop at the edge. Mobs inside stand still. |
| After 30 s | Walled as well: red particles show the edge. Walking, flying, pearls, chorus fruit, portals and boarding vehicles into the area are stopped, and anyone inside is moved to the nearest safe spot outside. |
| Contact back | The homes swap missed changes. Once that home has caught this one up, the area opens. |

Players registered to the area's home are let through as usual, even while their home is down.

## Not built yet

- A host list, once applied at a home, is not reversed. If votes reach two homes in very different
  orders, they could apply different lists before the late votes arrive (it needs two lists open
  at once and a near tie).
- Join codes hold IPv4 addresses only, taken from `announce`; set it on homes that invite.
- A passed long-split vote is carried out by the home that proposed it; if that home never comes
  back, the block stays as it is (any host can propose it again).
- Clash numbers are per home, and a clash may be logged more than once at one home when the other
  side changed the block several times.
- The change log grows forever (no snapshots or trimming yet; options are in
  [docs/compaction.md](docs/compaction.md)).
- A rollback puts back blocks only (not chest contents, sign text or mobs), and skips chunks
  saved in the rare over-size `.mcc` files.
- Fluids still flow at every home (chunk checks compare water and lava
  sources only, not flowing fluid), and
  redstone wiring, repeaters, observers and doors compute at every home (pistons and dispensers
  run only at the chunk's runner).
- XP orbs exist only at the runner. Item frames, armor stands, boats and minecarts are not shared.
- A copy mob's full data (name tag, saddle, villager trades) is refreshed now and then and on
  handover, so it can lag behind; villager trades can differ between homes.
- Every hopper move is a stored change, so busy item sorters grow the change log quickly.
- Mobs stand still for about three seconds when control of their chunk moves.
- Items inside entities (donkeys, minecart chests, item frames) are not shared.
- A copy taken back from a player who went offline is logged as kept, not removed.
- `dupes.log` over-reports: a take that found the items already gone is logged as kept even when
  no copy was made.
- The record of recent takes lives in memory, so a clash that settles after a crash is logged as
  kept rather than taken back.
- Shared items don't merge into stacks on the ground.
- Remote players are not tab-list entries (they are named in its footer).
- Remote players show only in loaded chunks (near someone at this home).
- The wall is drawn for each player near it; a player riding a fast vehicle or elytra can clip a
  corner before the next check moves them out (within a second).
- A move request (`/reregister <home>`) reaches only a home directly linked to the player's server.
