package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.merlinlcb.dirtblock.proto.BlockStamp;
import com.merlinlcb.dirtblock.proto.ChunkStamps;
import com.merlinlcb.dirtblock.proto.Stamp;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The stamp of the last change to each block, kept inside the chunk itself so it is saved, copied
 * and restored with the world. Read once when first needed, written back when the chunk unloads
 * or the world saves.
 */
final class BlockStamps implements Listener {
    /** A block's last change: its stamp, who placed it here (if a player here did), what breaking it dropped. */
    record Rec(Stamp stamp, UUID player, List<UUID> drops) {}

    private static final class Cached {
        final Map<Integer, Rec> blocks;
        boolean dirty;
        Cached(Map<Integer, Rec> blocks) { this.blocks = blocks; }
    }

    private final NamespacedKey key;
    private final Hlc hlc;
    private final Map<World, Map<Long, Cached>> cache = new HashMap<>();

    BlockStamps(DirtblockPlugin plugin, Hlc hlc) {
        this(plugin, hlc, "stamps");
    }

    /** A second set under another name: containers keep the stamp of their last contents change. */
    BlockStamps(DirtblockPlugin plugin, Hlc hlc, String name) {
        this.key = new NamespacedKey(plugin, name);
        this.hlc = hlc;
    }

    private static int index(Block b) {
        return (b.getY() << 8) | ((b.getZ() & 15) << 4) | (b.getX() & 15);
    }

    private Cached chunk(Block b) {
        Chunk c = b.getChunk();
        return cache.computeIfAbsent(b.getWorld(), w -> new HashMap<>())
                .computeIfAbsent(c.getChunkKey(), k -> new Cached(read(c)));
    }

    Rec get(Block b) {
        Rec r = chunk(b).blocks.get(index(b));
        if (r == null || !r.stamp().getHomeId().isEmpty()) return r;
        // Stamped here before the sync service first said which home this is.
        Stamp s = r.stamp().toBuilder().setHomeId(hlc.homeId()).build();
        return new Rec(s, r.player(), r.drops());
    }

    /** A copy of every stamp in a chunk, by index; safe to read off the main thread. */
    Map<Integer, Rec> all(Chunk c) {
        Cached cached = cache.computeIfAbsent(c.getWorld(), w -> new HashMap<>())
                .computeIfAbsent(c.getChunkKey(), k -> new Cached(read(c)));
        return new HashMap<>(cached.blocks);
    }

    void put(Block b, Rec r) {
        Cached c = chunk(b);
        c.blocks.put(index(b), r);
        c.dirty = true;
    }

    private Map<Integer, Rec> read(Chunk c) {
        Map<Integer, Rec> out = new HashMap<>();
        byte[] raw = c.getPersistentDataContainer().get(key, PersistentDataType.BYTE_ARRAY);
        if (raw == null) return out;
        try {
            ChunkStamps cs = ChunkStamps.parseFrom(raw);
            for (BlockStamp bs : cs.getBlocksList()) {
                String home = bs.getHome() < cs.getHomesCount() ? cs.getHomes(bs.getHome()) : "";
                Stamp s = Stamp.newBuilder().setTimeMs(bs.getTimeMs()).setCounter(bs.getCounter()).setHomeId(home).build();
                List<UUID> drops = new ArrayList<>();
                for (ByteString d : bs.getDropsList()) drops.add(Ids.uuid(d));
                out.put(bs.getIndex(), new Rec(s, Ids.uuid(bs.getPlayer()), drops));
            }
        } catch (InvalidProtocolBufferException e) {
            // Losing stamps only means a late change could undo a newer one here; never fatal.
        }
        return out;
    }

    private void write(Chunk c, Cached cached) {
        ChunkStamps.Builder cs = ChunkStamps.newBuilder();
        Map<String, Integer> homes = new HashMap<>();
        for (Map.Entry<Integer, Rec> e : cached.blocks.entrySet()) {
            Rec r = e.getValue();
            Integer h = homes.get(r.stamp().getHomeId());
            if (h == null) {
                h = homes.size();
                homes.put(r.stamp().getHomeId(), h);
                cs.addHomes(r.stamp().getHomeId());
            }
            BlockStamp.Builder bs = BlockStamp.newBuilder().setIndex(e.getKey())
                    .setTimeMs(r.stamp().getTimeMs()).setCounter(r.stamp().getCounter()).setHome(h);
            if (r.player() != null) bs.setPlayer(Ids.bytes(r.player()));
            for (UUID d : r.drops()) bs.addDrops(Ids.bytes(d));
            cs.addBlocks(bs);
        }
        c.getPersistentDataContainer().set(key, PersistentDataType.BYTE_ARRAY, cs.build().toByteArray());
        cached.dirty = false;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onUnload(ChunkUnloadEvent e) {
        Map<Long, Cached> perWorld = cache.get(e.getWorld());
        if (perWorld == null) return;
        Cached c = perWorld.remove(e.getChunk().getChunkKey());
        if (c != null && c.dirty) write(e.getChunk(), c);
    }

    /** Write every changed chunk back; called before the world saves and on shutdown. */
    void flush() {
        for (Map.Entry<World, Map<Long, Cached>> w : cache.entrySet()) {
            for (Map.Entry<Long, Cached> e : w.getValue().entrySet()) {
                if (!e.getValue().dirty) continue;
                long k = e.getKey();
                int x = (int) k, z = (int) (k >> 32);
                if (w.getKey().isChunkLoaded(x, z)) write(w.getKey().getChunkAt(x, z), e.getValue());
            }
        }
    }
}
