package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.BlockStamp;
import com.merlinlcb.dirtblock.proto.ChunkCheck;
import com.merlinlcb.dirtblock.proto.ChunkSections;
import com.merlinlcb.dirtblock.proto.ContainerState;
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

    /** Containers changed by a player this recently are left out: the change may still be on its way. */
    private static final long CONTAINER_SETTLE_MS = 15_000;

    /** A container's contents and the stamp of the last player change to them. */
    record Held(int index, ByteString items, Stamp stamp, String seen) {}
    long containersMended;

    // ---- nightly sweep -------------------------------------------------------------------
    /** Every chunk changed here since the last sweep, saved across restarts. */
    private final Set<String> nightly = new LinkedHashSet<>();
    /** Chunks still to check in the sweep under way. */
    private final ArrayDeque<String> sweep = new ArrayDeque<>();
    private final Path nightlyFile;
    private final java.time.LocalTime nightlyAt;
    private final int nightlyPerTick;
    private java.time.LocalDate lastSweep;
    private boolean nightlyDirty;
    private int sweepTotal, sweepLoading;
    private long sweepStarted;

    ChunkChecker(DirtblockPlugin plugin, Path dir) {
        this.plugin = plugin;
        this.logFile = dir.resolve("repairs.log");
        this.nightlyFile = dir.resolve("nightly-chunks.txt");
        java.time.LocalTime at;
        try {
            at = java.time.LocalTime.parse(plugin.getConfig().getString("nightly-check-at", "04:00"));
        } catch (java.time.format.DateTimeParseException e) {
            plugin.getLogger().warning("nightly-check-at is not a time like 04:00; using 04:00");
            at = java.time.LocalTime.of(4, 0);
        }
        this.nightlyAt = at;
        this.nightlyPerTick = Math.max(1, plugin.getConfig().getInt("nightly-checks-per-second", 4) / 2);
        loadNightly();
        this.radius = plugin.getConfig().getInt("check-radius", 3);
        this.settleMs = plugin.getConfig().getLong("check-after-change-ms", 3000);
        this.ignored = new java.util.HashSet<>(plugin.getConfig().getStringList("check-ignore-properties"));
    }

    /** A player or the world here changed this block: check its chunk soon. */
    void changed(Block b) {
        ChunkKey k = new ChunkKey(b.getWorld(), b.getX() >> 4, b.getZ() >> 4);
        dirty.remove(k);
        dirty.put(k, System.currentTimeMillis());
        note(k);
    }

    /** A container here changed: check its chunk once the change has settled at every home. */
    void containerChanged(Block b) {
        ChunkKey k = new ChunkKey(b.getWorld(), b.getX() >> 4, b.getZ() >> 4);
        dirty.remove(k);
        dirty.put(k, System.currentTimeMillis() + CONTAINER_SETTLE_MS + 1000 - settleMs);
        note(k);
    }

    private void note(ChunkKey k) {
        if (nightly.add(k.world.getName() + " " + k.x + " " + k.z)) nightlyDirty = true;
    }

    /** Start the nightly sweep now (also what the timer does). */
    String startSweep() {
        if (!sweep.isEmpty()) return "A sweep is already under way: " + sweep.size() + " of " + sweepTotal + " chunks left.";
        sweep.addAll(nightly);
        nightly.clear();
        nightlyDirty = true;
        lastSweep = java.time.LocalDate.now();
        sweepTotal = sweep.size();
        sweepStarted = System.currentTimeMillis();
        saveNightly();
        String msg = "Nightly check: comparing " + sweepTotal + " chunks changed here with the other homes.";
        plugin.getLogger().info(msg);
        return msg;
    }

    private void nightlyTick() {
        if (sweep.isEmpty() && lastSweep != null && !lastSweep.isBefore(java.time.LocalDate.now())) return;
        if (sweep.isEmpty()) {
            java.time.LocalDateTime now = java.time.LocalDateTime.now();
            if (now.toLocalTime().isBefore(nightlyAt)) return;
            // First start ever: wait for tonight rather than sweeping at once.
            if (lastSweep == null) { lastSweep = now.toLocalDate(); nightlyDirty = true; return; }
            if (nightly.isEmpty()) { lastSweep = now.toLocalDate(); nightlyDirty = true; return; }
            startSweep();
        }
        // A few chunks a tick, loaded off the main thread; never more than a handful loading at once.
        for (int i = 0; i < nightlyPerTick && !sweep.isEmpty() && sweepLoading < 8; i++) {
            String[] f = sweep.poll().split(" ");
            World w = Bukkit.getWorld(f[0]);
            if (w == null) continue;
            int x = Integer.parseInt(f[1]), z = Integer.parseInt(f[2]);
            ChunkKey k = new ChunkKey(w, x, z);
            if (w.isChunkLoaded(x, z)) { sendCheck(k); continue; }
            sweepLoading++;
            w.getChunkAtAsync(x, z, false).whenComplete((c, err) -> {
                sweepLoading--;
                if (c != null) sendCheck(k);
            });
        }
        if (sweep.isEmpty()) {
            String msg = "Nightly check done: " + sweepTotal + " chunks compared in "
                    + (System.currentTimeMillis() - sweepStarted) / 1000 + " s.";
            plugin.getLogger().info(msg);
            recent.addLast(msg);
            while (recent.size() > 10) recent.removeFirst();
            saveNightly();
        }
    }

    private void loadNightly() {
        try {
            if (!Files.exists(nightlyFile)) return;
            for (String line : Files.readAllLines(nightlyFile, StandardCharsets.UTF_8)) {
                if (line.startsWith("# last ")) lastSweep = java.time.LocalDate.parse(line.substring(7).trim());
                else if (!line.isBlank() && !line.startsWith("#")) nightly.add(line.trim());
            }
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("Could not read " + nightlyFile + ": " + e);
        }
    }

    /** Saves the chunks still to check: those changed since the sweep and those the sweep has not reached. */
    void saveNightly() {
        if (!nightlyDirty && sweep.isEmpty()) return;
        List<String> lines = new ArrayList<>();
        lines.add("# Chunks changed here, compared with the other homes at nightly-check-at.");
        if (lastSweep != null) lines.add("# last " + lastSweep);
        lines.addAll(sweep);
        lines.addAll(nightly);
        try {
            Path tmp = nightlyFile.resolveSibling(nightlyFile.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, nightlyFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            nightlyDirty = false;
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save " + nightlyFile + ": " + e);
        }
    }

    /** Called every few ticks: send one check. */
    void tick() {
        if (!plugin.link().connected() || plugin.hlc().homeId().isEmpty()) return;
        if (Bukkit.getCurrentTick() % 1200 == 5 && nightlyDirty) saveNightly();
        nightlyTick();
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
        List<Held> held = held(c);
        int minSection = k.world.getMinHeight() >> 4, maxSection = k.world.getMaxHeight() >> 4;
        String home = plugin.hlc().homeId();
        async(() -> {
            ChunkCheck.Builder cc = ChunkCheck.newBuilder().setHomeId(home)
                    .setDimension(Ids.dimension(k.world)).setX(k.x).setZ(k.z).setMinSection(minSection)
                    .setContainers(hashHeld(held));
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
        List<Held> held = held(c);
        String key = worldKey(c.getWorld());
        int minSection = c.getWorld().getMinHeight() >> 4, maxSection = c.getWorld().getMaxHeight() >> 4;
        async(() -> {
            List<Integer> differ = new ArrayList<>();
            for (int s = minSection; s < maxSection; s++) {
                int i = s - cc.getMinSection();
                long theirs = i >= 0 && i < cc.getHashesCount() ? cc.getHashes(i) : 0;
                if (hash(snap, s) != theirs) differ.add(s);
            }
            boolean containersDiffer = hashHeld(held) != cc.getContainers();
            if (differ.isEmpty() && !containersDiffer) return;
            sectionsDiffered += differ.size();
            ChunkSections out = sections(snap, stamps, differ, me, cc.getHomeId(), cc.getDimension(), cc.getX(), cc.getZ(), false,
                    containersDiffer ? held : List.of()).toBuilder().setWorldKey(key).build();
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
        // Blocks no player changed (no stamp at either home) are the world generator's, or a change
        // the watcher missed. Take them only from a home with the same world, and only a few per
        // chunk: a mismatched world would otherwise pour its terrain over this one.
        boolean sameWorld = cs.getWorldKey().isEmpty() || cs.getWorldKey().equals(worldKey(w));
        if (!sameWorld) warnWorld(cs.getHomeId(), cs.getWorldKey(), worldKey(w));
        int loose = 0;
        if (sameWorld) for (Section sec : cs.getSectionsList()) loose += mend(c, cs, sec, me, true, true);
        boolean takeLoose = sameWorld && loose <= MAX_UNSTAMPED;
        if (sameWorld && !takeLoose) warnMany(cs.getHomeId(), cs.getDimension(), cs.getX(), cs.getZ(), loose);
        for (Section sec : cs.getSectionsList()) {
            ys.add(sec.getY());
            mended += mend(c, cs, sec, me, takeLoose, false);
        }
        int boxes = cs.getContainersCount() > 0 ? mendContainers(c, cs, me) : 0;
        if (boxes > 0) {
            containersMended += boxes;
            String msg = "Mended " + boxes + " container(s) in chunk " + cs.getX() + "," + cs.getZ() + " to match " + cs.getHomeId();
            plugin.getLogger().info(msg);
            recent.addFirst(msg);
            while (recent.size() > 10) recent.removeLast();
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
        List<Held> held = cs.getContainersCount() > 0 ? held(c) : List.of();
        String key = worldKey(c.getWorld());
        async(() -> {
            ChunkSections out = sections(snap, stamps, ys, me, cs.getHomeId(), cs.getDimension(), cs.getX(), cs.getZ(), true, held)
                    .toBuilder().setWorldKey(key).build();
            plugin.link().send(Envelope.newBuilder().setSections(out).build(), true);
        });
    }

    /** Most blocks without a stamp taken from another home in one chunk: more means the worlds differ. */
    static final int MAX_UNSTAMPED = 512;
    private final Set<String> warned = new java.util.HashSet<>();
    private final Map<World, String> keys = new HashMap<>();

    /** The world's seed and generator, which decide its untouched terrain. Main thread. */
    String worldKey(World w) {
        return keys.computeIfAbsent(w, x -> {
            @SuppressWarnings("deprecation") String type = String.valueOf(x.getWorldType());
            String gen = x.getGenerator() == null ? "vanilla" : x.getGenerator().getClass().getName();
            return x.getSeed() + "/" + type + "/" + gen;
        });
    }

    private void warnWorld(String home, String theirs, String ours) {
        if (!warned.add("world " + home + " " + theirs)) return;
        String msg = home + "'s world was made with another seed or generator (" + theirs + "; here " + ours
                + "): only player changes are taken from it, never its terrain. Its world copy was probably never put in place.";
        plugin.getLogger().warning(msg);
        for (Player p : Bukkit.getOnlinePlayers()) if (p.isOp()) p.sendMessage(net.kyori.adventure.text.Component.text("[Dirtblock] " + msg, net.kyori.adventure.text.format.NamedTextColor.RED));
    }

    private void warnMany(String home, String dim, int x, int z, int n) {
        String msg = "Chunk " + x + "," + z + " (" + dim + ") differs from " + home + " in " + n
                + " blocks no player changed: not mended, the worlds may differ there.";
        if (warned.add("many " + home + " " + dim + " " + x + " " + z)) plugin.getLogger().warning(msg);
    }

    /**
     * Take another home's block where its stamp is later. Blocks with no stamp at either home are
     * taken only if {@code loose}. With {@code dry}, nothing changes: the count is of loose blocks it would take.
     */
    private int mend(Chunk c, ChunkSections cs, Section sec, String me, boolean loose, boolean dry) {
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
            boolean unstamped = theirs == null && ours == null;
            if (dry) {
                if (unstamped) n++;
                continue;
            }
            if (unstamped && !loose) continue;
            BlockData data;
            try {
                data = Bukkit.createBlockData(palette.get(p));
            } catch (IllegalArgumentException e) {
                continue;
            }
            SharedContainers.setQuietly(b, data);
            if (theirs != null) plugin.stamps().put(b, new BlockStamps.Rec(theirs, null, List.of()));
            log(b, mine, palette.get(p), ours, theirs, cs.getHomeId());
            n++;
        }
        return n;
    }

    // ---- containers ------------------------------------------------------------------------

    private static int index(Block b) {
        return (b.getY() << 8) | ((b.getZ() & 15) << 4) | (b.getX() & 15);
    }

    /** The chunk's containers that no player changed lately, by index. Main thread. */
    private List<Held> held(Chunk c) {
        long cutoff = System.currentTimeMillis() - CONTAINER_SETTLE_MS;
        List<Held> out = new ArrayList<>();
        for (org.bukkit.block.BlockState st : c.getTileEntities(false)) {
            Block b = st.getBlock();
            org.bukkit.inventory.Inventory inv = SharedContainers.inventory(b);
            if (inv == null) continue;
            BlockStamps.Rec r = plugin.containers().stamps().get(b);
            Stamp s = r == null ? null : r.stamp();
            if (s != null && s.getTimeMs() > cutoff) continue;
            out.add(new Held(index(b), ByteString.copyFrom(org.bukkit.inventory.ItemStack.serializeItemsAsBytes(inv.getContents())), s, plugin.containers().seenRaw(b)));
        }
        out.sort(java.util.Comparator.comparingInt(Held::index));
        return out;
    }

    private static long hashHeld(List<Held> held) {
        if (held.isEmpty()) return 0;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Held h : held) {
                md.update(Integer.toString(h.index()).getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(fmt(h.stamp()).getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(h.items().toByteArray());
                md.update((byte) 0);
            }
            byte[] d = md.digest();
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (d[i] & 0xff);
            return v == 0 ? 1 : v;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Another home's container contents: keep the ones with the later stamp. Equal stamps with
     * different contents (two changes landed in different slots) go to the home whose id sorts
     * first.
     */
    private int mendContainers(Chunk c, ChunkSections cs, String me) {
        long cutoff = System.currentTimeMillis() - CONTAINER_SETTLE_MS;
        boolean theyWinTies = cs.getHomeId().compareTo(me) < 0;
        int n = 0;
        for (ContainerState t : cs.getContainersList()) {
            int idx = t.getIndex();
            Block b = c.getBlock(idx & 15, idx >> 8, (idx >> 4) & 15);
            org.bukkit.inventory.Inventory inv = SharedContainers.inventory(b);
            if (inv == null) continue;
            Stamp theirs = t.getTimeMs() == 0 ? null : Stamp.newBuilder().setTimeMs(t.getTimeMs()).setCounter(t.getCounter())
                    .setHomeId(t.getHome() < cs.getHomesCount() ? cs.getHomes(t.getHome()) : "").build();
            if (theirs != null && theirs.getTimeMs() > cutoff) continue;
            BlockStamps.Rec r = plugin.containers().stamps().get(b);
            Stamp ours = r == null ? null : r.stamp();
            if (ours != null && ours.getTimeMs() > cutoff) continue; // changed lately here
            ByteString mine = ByteString.copyFrom(org.bukkit.inventory.ItemStack.serializeItemsAsBytes(inv.getContents()));
            int cmp = compare(theirs, ours);
            if (mine.equals(t.getItems())) {
                if (cmp > 0) plugin.containers().stamps().put(b, new BlockStamps.Rec(theirs, null, List.of()));
                continue;
            }
            if (!(cmp > 0 || (cmp == 0 && theyWinTies))) continue;
            plugin.containers().sendPending(b);
            String was = SharedContainers.dump(b);
            org.bukkit.inventory.ItemStack[] items = org.bukkit.inventory.ItemStack.deserializeItemsFromBytes(t.getItems().toByteArray());
            Map<String, Integer> before = tally(inv.getContents());
            inv.setContents(java.util.Arrays.copyOf(items, inv.getSize()));
            plugin.containers().setSeenRaw(b, t.getSeen()); // what the copied contents hold
            // Copying another home's contents can make or lose items: write any difference down.
            Map<String, Integer> after = tally(inv.getContents());
            java.util.Set<String> kinds = new java.util.TreeSet<>(before.keySet());
            kinds.addAll(after.keySet());
            for (String kind : kinds) {
                int d = after.getOrDefault(kind, 0) - before.getOrDefault(kind, 0);
                if (d != 0) plugin.dupes().log(d > 0 ? "kept" : "lost", Math.abs(d), kind, SharedContainers.where(b),
                        "repair", "contents copied from " + cs.getHomeId() + " after the copies differed");
            }
            if (theirs != null) plugin.containers().stamps().put(b, new BlockStamps.Rec(theirs, null, List.of()));
            log(b, "items[" + was + "]", "items[" + SharedContainers.dump(b) + "]", ours, theirs, cs.getHomeId());
            n++;
        }
        return n;
    }

    private static Map<String, Integer> tally(org.bukkit.inventory.ItemStack[] items) {
        Map<String, Integer> m = new HashMap<>();
        for (org.bukkit.inventory.ItemStack i : items) if (i != null && !i.getType().isAir()) m.merge(SharedContainers.name(i), i.getAmount(), Integer::sum);
        return m;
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

    static String fmt(Stamp s) {
        return s == null ? "-" : s.getTimeMs() + "." + s.getCounter() + "@" + s.getHomeId();
    }

    List<String> status() {
        List<String> out = new ArrayList<>();
        out.add("Chunk checks sent: " + checksSent + ", sections that differed: " + sectionsDiffered
                + ", blocks mended here: " + blocksMended + ", containers mended here: " + containersMended);
        out.add(nightlyStatus());
        out.addAll(recent);
        return out;
    }

    String nightlyStatus() {
        return sweep.isEmpty()
                ? "Nightly check at " + nightlyAt + ": " + nightly.size() + " chunks noted" + (lastSweep == null ? "" : ", last ran " + lastSweep)
                : "Nightly check under way: " + sweep.size() + " of " + sweepTotal + " chunks left";
    }

    // ---- hashing and encoding (off the main thread) --------------------------------------

    private ChunkSections sections(ChunkSnapshot snap, Map<Integer, BlockStamps.Rec> stamps, List<Integer> ys,
                                   String me, String to, String dim, int cx, int cz, boolean reply, List<Held> held) {
        ChunkSections.Builder out = ChunkSections.newBuilder().setHomeId(me).setToHome(to)
                .setDimension(dim).setX(cx).setZ(cz).setReply(reply);
        Map<String, Integer> homes = new HashMap<>();
        for (Held h : held) {
            ContainerState.Builder st = ContainerState.newBuilder().setIndex(h.index()).setItems(h.items()).setSeen(h.seen());
            if (h.stamp() != null) {
                String hid = h.stamp().getHomeId().isEmpty() ? me : h.stamp().getHomeId();
                Integer hi = homes.get(hid);
                if (hi == null) {
                    hi = homes.size();
                    homes.put(hid, hi);
                    out.addHomes(hid);
                }
                st.setTimeMs(h.stamp().getTimeMs()).setCounter(h.stamp().getCounter()).setHome(hi);
            }
            out.addContainers(st);
        }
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
        // Flowing water and lava are worked out again at every home from their sources, a tick
        // or two apart: comparing them would mend fluids in mid-flow. Sources still count.
        if ((state.startsWith("minecraft:water[level=") || state.startsWith("minecraft:lava[level="))
                && !state.startsWith("=0]", state.indexOf('='))) return "minecraft:air";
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
