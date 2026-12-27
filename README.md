# Dirtblock

One Minecraft world shared by several homes. Every home runs a full Paper server with the whole
world; a small sync service links the homes and passes each change along.

This is **stage 1**: creative mode, with movement, chat and block changes shared between homes.
Players at other homes appear as Mannequins with their name and skin.

Items on the ground are shared too: a dropped item appears at every home, and whoever picks it up
first takes it. Two players grabbing the same item at the same moment can both keep it; that rare
duplicate is the price of no waiting.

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

## Not in stage 1

- Catching up: a change made while two homes are apart is not sent later. Keep them linked.
- Block contents (signs, chests), items in containers, mobs, redstone and fluids that flow on their own.
- Shared items don't merge into stacks on the ground.
- Remote players are not in the tab list, and they can't be hit.
- Remote players show only in loaded chunks (near someone at this home).
