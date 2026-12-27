package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.BlockStamp;
import com.merlinlcb.dirtblock.proto.ChunkCheck;
import com.merlinlcb.dirtblock.proto.ChunkSections;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.Section;
import com.merlinlcb.dirtblock.proto.Stamp;
import com.google.protobuf.ByteString;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compares chunks with the other homes and mends what differs (see ChunkCheck in the proto).
 * Chunks a player here just changed are checked a few seconds later; besides those, the chunks
 * around players are checked in turn. Whatever is mended goes in {@code repairs.log}: each line
 * there is a change the watcher missed, and so a gap worth closing.
 */
final class ChunkChecker {
    /** Properties left out of the comparison: they change by themselves at every home (growth, power, light). */
    private final Set<String> ignored;
    private final DirtblockPlugin plugin;
    private final Path logFile;
    private final int radius;
    private final long settleMs;
    /** Chunks changed here, and when; checked once they have been quiet for settleMs. */
    private final Map<ChunkKey, Long> dirty = new LinkedHashMap<>();
    /** Chunks around players still to check this round. */
    private final ArrayDeque<ChunkKey> round = new ArrayDeque<>();
    /** Normalised states, cached: a chunk has few distinct ones. Only touched off the main thread one task at a time. */
    private final Map<BlockData, String[]> names = new HashMap<>();

    long checksSent, sectionsDiffered, blocksMended;
    private final ArrayDeque<String> recent = new ArrayDeque<>();

    record ChunkKey(World world, int x, int z) {}

    ChunkChecker(DirtblockPlugin plugin, Path dir) {
        this.plugin = plugin;
        this.logFile = dir.resolve("repairs.log");
        this.radius = plugin.getConfig().getInt("check-radius", 3);
        this.settleMs = plugin.getConfig().getLong("check-after-change-ms", 3000);
        this.ignored = new java.util.HashSet<>(plugin.getConfig().getStringList("check-ignore-properties"));
    }

    /** A player or the world here changed this block: check its chunk soon. */
    void changed(Block b) {
        ChunkKey k = new ChunkKey(b.getWorld(), b.getX() >> 4, b.getZ() >> 4);
        dirty.remove(k);
        dirty.put(k, System.currentTimeMillis());
    }

    /** Called every few ticks: send one check. */
    void tick() {
        if (!plugin.link().connected() || plugin.hlc().homeId().isEmpty()) return;
        ChunkKey next = null;
        long now = System.currentTimeMillis();
        var it = dirty.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            if (now - e.getValue() >= settleMs) {
                next = e.getKey();
                it.remove();
                break;
            }
        }
        if (next != null) {
            sendCheck(next, true); // just changed here: worth loading again if it has unloaded
            return;
        }
        while (next == null) {
            if (round.isEmpty() && !refillRound()) return;
            ChunkKey k = round.poll();
            if (k != null && k.world.isChunkLoaded(k.x, k.z)) next = k;
        }
        sendCheck(next);
    }

    private boolean refillRound() {
        Set<ChunkKey> keys = new LinkedHashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            int cx = p.getLocation().getBlockX() >> 4, cz = p.getLocation().getBlockZ() >> 4;
            // Nearest first.
            for (int r = 0; r <= radius; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) == r) keys.add(new ChunkKey(p.getWorld(), cx + dx, cz + dz));
                    }
                }
            }
        }
        round.addAll(keys);
        return !keys.isEmpty();
    }

    /** Check this chunk now if it is loaded; /dirtblock check loads it first. */
    void sendCheck(ChunkKey k) {
        sendCheck(k, false);
    }

    void sendCheck(ChunkKey k, boolean load) {
        if (!k.world.isChunkLoaded(k.x, k.z) && !(load && k.world.isChunkGenerated(k.x, k.z))) return;
        Chunk c = k.world.getChunkAt(k.x, k.z);
        ChunkSnapshot snap = c.getChunkSnapshot(false, false, false);
        int minSection = k.world.getMinHeight() >> 4, maxSection = k.world.getMaxHeight() >> 4;
        String home = plugin.hlc().homeId();
        async(() -> {
            ChunkCheck.Builder cc = ChunkCheck.newBuilder().setHomeId(home)
                    .setDimension(Ids.dimension(k.world)).setX(k.x).setZ(k.z).setMinSection(minSection);
            for (int s = minSection; s < maxSection; s++) cc.addHashes(hash(snap, s));
            plugin.link().send(Envelope.newBuilder().setCheck(cc).build(), true);
            checksSent++;
        });
    }

    /** Another home's check: answer with our blocks wherever our hashes differ. */
    void receive(ChunkCheck cc) {
        String me = plugin.hlc().homeId();
        if (me.isEmpty() || cc.getHomeId().equals(me)) return;
        World w = Ids.world(cc.getDimension());
        if (w == null) return;
        if (w.isChunkLoaded(cc.getX(), cc.getZ())) {
            answer(w.getChunkAt(cc.getX(), cc.getZ()), cc, me);
        } else {
            // Loaded (or generated) off the main thread. Their players are near it, so it is
            // part of the world in play even if nobody here has been there.
            w.getChunkAtAsync(cc.getX(), cc.getZ(), true).thenAccept(c -> { if (c != null) answer(c, cc, me); });
        }
    }

    private void answer(Chunk c, ChunkCheck cc, String me) {
        ChunkSnapshot snap = c.getChunkSnapshot(false, false, false);
        Map<Integer, BlockStamps.Rec> stamps = plugin.stamps().all(c);
        int minSection = c.getWorld().getMinHeight() >> 4, maxSection = c.getWorld().getMaxHeight() >> 4;
        async(() -> {
            List<Integer> differ = new ArrayList<>();
            for (int s = minSection; s < maxSection; s++) {
                int i = s - cc.getMinSection();
                long theirs = i >= 0 && i < cc.getHashesCount() ? cc.getHashes(i) : 0;
                if (hash(snap, s) != theirs) differ.add(s);
            }
            if (differ.isEmpty()) return;
            sectionsDiffered += differ.size();
            ChunkSections out = sections(snap, stamps, differ, me, cc.getHomeId(), cc.getDimension(), cc.getX(), cc.getZ(), false);
            plugin.link().send(Envelope.newBuilder().setSections(out).build(), true);
        });
    }

    /** Blocks from another home for sections that differ: keep the later of each, then answer if asked. */
    void receive(ChunkSections cs) {
        String me = plugin.hlc().homeId();
        if (me.isEmpty() || !cs.getToHome().equals(me)) return;
        World w = Ids.world(cs.getDimension());
        if (w == null) return;
        Chunk c = w.getChunkAt(cs.getX(), cs.getZ());
        int mended = 0;
        List<Integer> ys = new ArrayList<>();
        for (Section sec : cs.getSectionsList()) {
            ys.add(sec.getY());
            mended += mend(c, cs, sec, me);
        }
        if (mended > 0) {
            blocksMended += mended;
            String msg = "Mended " + mended + " block(s) in chunk " + cs.getX() + "," + cs.getZ() + " ("
                    + cs.getDimension() + ") to match " + cs.getHomeId();
            plugin.getLogger().info(msg);
            recent.addFirst(msg);
            while (recent.size() > 10) recent.removeLast();
        }
        if (cs.getReply()) return;
        ChunkSnapshot snap = c.getChunkSnapshot(false, false, false);
        Map<Integer, BlockStamps.Rec> stamps = plugin.stamps().all(c);
        async(() -> {
            ChunkSections out = sections(snap, stamps, ys, me, cs.getHomeId(), cs.getDimension(), cs.getX(), cs.getZ(), true);
            plugin.link().send(Envelope.newBuilder().setSections(out).build(), true);
        });
    }

    private int mend(Chunk c, ChunkSections cs, Section sec, String me) {
        if (sec.getBlocks().size() != 8192) return 0;
        Map<Integer, Stamp> theirStamps = new HashMap<>();
        for (BlockStamp bs : sec.getStampsList()) {
            String home = bs.getHome() < cs.getHomesCount() ? cs.getHomes(bs.getHome()) : "";
            theirStamps.put(bs.getIndex(), Stamp.newBuilder().setTimeMs(bs.getTimeMs())
                    .setCounter(bs.getCounter()).setHomeId(home).build());
        }
        List<String> palette = sec.getPaletteList();
        String[] theirNorm = new String[palette.size()];
        for (int i = 0; i < theirNorm.length; i++) theirNorm[i] = normalise(palette.get(i));
        byte[] blocks = sec.getBlocks().toByteArray();
        boolean theyWinTies = cs.getHomeId().compareTo(me) < 0;
        int baseY = sec.getY() << 4, n = 0;
        for (int i = 0; i < 4096; i++) {
            int p = ((blocks[i * 2] & 0xff) << 8) | (blocks[i * 2 + 1] & 0xff);
            if (p >= palette.size()) continue;
            int x = i & 15, z = (i >> 4) & 15, y = baseY + (i >> 8);
            Block b = c.getBlock(x, y, z);
            String mine = b.getBlockData().getAsString();
            if (normalise(mine).equals(theirNorm[p])) continue;
            Stamp theirs = theirStamps.get((y << 8) | (z << 4) | x);
            BlockStamps.Rec rec = plugin.stamps().get(b);
            Stamp ours = rec == null ? null : rec.stamp();
            int cmp = compare(theirs, ours);
            if (cmp < 0 || (cmp == 0 && !theyWinTies)) continue;
            BlockData data;
            try {
                data = Bukkit.createBlockData(palette.get(p));
            } catch (IllegalArgumentException e) {
                continue;
            }
            b.setBlockData(data, false);
            if (theirs != null) plugin.stamps().put(b, new BlockStamps.Rec(theirs, null, List.of()));
            log(b, mine, palette.get(p), ours, theirs, cs.getHomeId());
            n++;
        }
        return n;
    }

    private static int compare(Stamp a, Stamp b) {
        if (a == null) return b == null ? 0 : -1;
        if (b == null) return 1;
        return Hlc.ORDER.compare(a, b);
    }

    private void log(Block b, String was, String now, Stamp ours, Stamp theirs, String from) {
        String line = String.join("\t", Long.toString(System.currentTimeMillis()), Ids.dimension(b.getWorld()),
                Integer.toString(b.getX()), Integer.toString(b.getY()), Integer.toString(b.getZ()),
                was, now, from, fmt(ours), fmt(theirs)) + "\n";
        try {
            Files.writeString(logFile, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not write " + logFile + ": " + e);
        }
    }

    private static String fmt(Stamp s) {
        return s == null ? "-" : s.getTimeMs() + "." + s.getCounter() + "@" + s.getHomeId();
    }

    List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("Chunk checks sent: " + checksSent + ", sections that differed: " + sectionsDiffered
                + ", blocks mended here: " + blocksMended);
        out.addAll(recent);
        return out;
    }

    // ---- hashing and encoding (off the main thread) --------------------------------------

    private ChunkSections sections(ChunkSnapshot snap, Map<Integer, BlockStamps.Rec> stamps, List<Integer> ys,
                                   String me, String to, String dim, int cx, int cz, boolean reply) {
        ChunkSections.Builder out = ChunkSections.newBuilder().setHomeId(me).setToHome(to)
                .setDimension(dim).setX(cx).setZ(cz).setReply(reply);
        Map<String, Integer> homes = new HashMap<>();
        for (int s : ys) {
            Section.Builder sec = Section.newBuilder().setY(s);
            Map<String, Integer> pal = new LinkedHashMap<>();
            byte[] blocks = new byte[8192];
            int baseY = s << 4;
            for (int i = 0; i < 4096; i++) {
                int x = i & 15, z = (i >> 4) & 15, y = baseY + (i >> 8);
                String state = names(snap.getBlockData(x, y, z))[0];
                int p = pal.computeIfAbsent(state, k -> pal.size());
                blocks[i * 2] = (byte) (p >> 8);
                blocks[i * 2 + 1] = (byte) p;
                BlockStamps.Rec r = stamps.get((y << 8) | (z << 4) | x);
                if (r != null) {
                    String h = r.stamp().getHomeId().isEmpty() ? me : r.stamp().getHomeId();
                    Integer hi = homes.get(h);
                    if (hi == null) {
                        hi = homes.size();
                        homes.put(h, hi);
                        out.addHomes(h);
                    }
                    sec.addStamps(BlockStamp.newBuilder().setIndex((y << 8) | (z << 4) | x)
                            .setTimeMs(r.stamp().getTimeMs()).setCounter(r.stamp().getCounter()).setHome(hi));
                }
            }
            sec.addAllPalette(pal.keySet()).setBlocks(ByteString.copyFrom(blocks));
            out.addSections(sec);
        }
        return out.build();
    }

    /** A section's hash over its normalised states; 0 when it is all air. */
    private long hash(ChunkSnapshot snap, int section) {
        Map<String, Integer> pal = new LinkedHashMap<>();
        byte[] idx = new byte[8192];
        int baseY = section << 4;
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, z = (i >> 4) & 15, y = baseY + (i >> 8);
            String n = names(snap.getBlockData(x, y, z))[1];
            int p = pal.computeIfAbsent(n, k -> pal.size());
            idx[i * 2] = (byte) (p >> 8);
            idx[i * 2 + 1] = (byte) p;
        }
        if (pal.size() == 1 && pal.containsKey("minecraft:air")) return 0;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String s : pal.keySet()) {
                md.update(s.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
            }
            md.update(idx);
            byte[] d = md.digest();
            long h = 0;
            for (int i = 0; i < 8; i++) h = (h << 8) | (d[i] & 0xff);
            return h == 0 ? 1 : h;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** [full state, normalised state]. */
    private String[] names(BlockData d) {
        synchronized (names) {
            return names.computeIfAbsent(d, k -> {
                String full = k.getAsString();
                return new String[]{full, normalise(full)};
            });
        }
    }

    /** All kinds of air are air; properties that tick by themselves are dropped. */
    String normalise(String state) {
        if (state.startsWith("minecraft:cave_air") || state.startsWith("minecraft:void_air")) return "minecraft:air";
        int open = state.indexOf('[');
        if (open < 0 || ignored.isEmpty()) return state;
        StringBuilder b = new StringBuilder(state.length()).append(state, 0, open);
        String[] props = state.substring(open + 1, state.length() - 1).split(",");
        boolean first = true;
        for (String p : props) {
            int eq = p.indexOf('=');
            if (eq > 0 && ignored.contains(p.substring(0, eq))) continue;
            b.append(first ? '[' : ',').append(p);
            first = false;
        }
        if (!first) b.append(']');
        return b.toString();
    }

    private void async(Runnable r) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Chunk check failed: " + e);
            }
        });
    }
}
