package com.merlinlcb.dirtblock;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.CommandSender;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Puts an area back the way it was in one of this home's backups, as new changes made here, so
 * every home gets them (a whole-home restore cannot undo griefing: the griefing is a shared change
 * like any other and comes back). The blocks are read from the backup's region files without
 * loading the backup as a world; only blocks that differ are changed, a few chunk sections a tick.
 * Then what blocks hold (chest items, sign text, banner patterns...) is put back and shared, and
 * mobs and things of the backup that are gone now are summoned again where this home runs them.
 */
final class Rollback {
    private static final int SECTIONS_PER_TICK = 8;

    private record Section(World world, int cx, int cy, int cz, String[] palette, long[] data) {}
    /** A block entity of the backup: its place and its data, ready for /data merge. */
    private record Tile(World world, int x, int y, int z, Map<String, Object> nbt) {}
    /** A mob or thing of the backup. */
    private record Thing(World world, String id, java.util.UUID uuid, double x, double y, double z, Map<String, Object> nbt) {}

    /** Not put back: they come and go by themselves, or stand for players at other homes. */
    private static final java.util.Set<String> SKIP = java.util.Set.of("minecraft:item", "minecraft:experience_orb",
            "minecraft:falling_block", "minecraft:tnt", "minecraft:lightning_bolt", "minecraft:area_effect_cloud",
            "minecraft:firework_rocket", "minecraft:marker", "minecraft:mannequin", "minecraft:fishing_bobber",
            "minecraft:eye_of_ender", "minecraft:evoker_fangs", "minecraft:player");

    private final DirtblockPlugin plugin;
    private final ArrayDeque<Section> queue = new ArrayDeque<>();
    private final ArrayDeque<Tile> tiles = new ArrayDeque<>();
    private final ArrayDeque<Thing> things = new ArrayDeque<>();
    private int tilesChanged, thingsBack, thingsElsewhere;
    private final Map<String, BlockData> cache = new HashMap<>(); // main thread only
    private CommandSender asker;
    private int minX, maxX, minZ, maxZ;
    private int changed, total;
    private long started;
    private String label = "";
    private volatile boolean reading;

    Rollback(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    boolean busy() {
        return reading || !queue.isEmpty() || !tiles.isEmpty() || !things.isEmpty();
    }

    /** The backups, oldest first. */
    List<Path> backups() {
        Path dir = plugin.backups().dir();
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().matches("dirtblock-.*\\.zip")).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** Start putting back the square of the given radius around x z; the reply says what happens. */
    String start(CommandSender sender, String which, World w, int x, int z, int radius) {
        if (busy()) return "A rollback is under way already.";
        List<Path> all = backups();
        Path zip = null;
        if (which.equals("latest")) {
            if (!all.isEmpty()) zip = all.getLast();
        } else {
            for (Path p : all) if (p.getFileName().toString().equals(which) || p.getFileName().toString().equals("dirtblock-" + which + ".zip")) zip = p;
            if (zip == null) for (Path p : all) if (p.getFileName().toString().contains(which)) zip = p; // a date or time is enough
        }
        if (zip == null) return "No backup " + which + ". Backups: " + (all.isEmpty() ? "none" : String.join(", ", all.stream().map(p -> p.getFileName().toString()).toList()));
        Path levelDir = levelFolder(w.getWorldFolder().toPath().toAbsolutePath().normalize());
        Path root = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        String regionPrefix = root.relativize(w.getWorldFolder().toPath().toAbsolutePath().normalize()).toString().replace('\\', '/') + "/region/";
        if (!levelDir.startsWith(root)) return "This world is outside the server folder; it is not in the backups.";
        asker = sender;
        minX = x - radius; maxX = x + radius; minZ = z - radius; maxZ = z + radius;
        changed = 0; total = 0; tilesChanged = 0; thingsBack = 0; thingsElsewhere = 0;
        started = System.currentTimeMillis();
        label = minX + ".." + maxX + ", " + minZ + ".." + maxZ + " from " + zip.getFileName();
        reading = true;
        Path zipF = zip;
        String entityPrefix = regionPrefix.substring(0, regionPrefix.length() - "region/".length()) + "entities/";
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<Section> found = new ArrayList<>();
            List<Tile> foundTiles = new ArrayList<>();
            List<Thing> foundThings = new ArrayList<>();
            String err = null;
            int missing = 0;
            try (ZipFile zf = new ZipFile(zipF.toFile())) {
                for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                    for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                        byte[] chunk = readChunk(zf, regionPrefix, cx, cz);
                        if (chunk == null) {
                            missing++;
                            continue;
                        }
                        sections(w, cx, cz, chunk, found, foundTiles);
                        byte[] ents = readChunk(zf, entityPrefix, cx, cz);
                        if (ents != null) things(w, ents, foundThings);
                    }
                }
            } catch (IOException | RuntimeException e) {
                err = e.toString();
            }
            String error = err;
            int miss = missing;
            Bukkit.getScheduler().runTask(plugin, () -> {
                reading = false;
                if (error != null) {
                    tell("Rollback FAILED reading " + zipF.getFileName() + ": " + error);
                    return;
                }
                if (miss > 0) tell("Rollback: " + miss + " chunk(s) of the area are not in that backup; they stay as they are.");
                queue.addAll(found);
                for (Tile t : foundTiles) if (inArea(t.x(), t.z())) tiles.add(t);
                for (Thing t : foundThings) if (inArea((int) Math.floor(t.x()), (int) Math.floor(t.z()))) things.add(t);
                if (!busy()) tell("Rollback: nothing to put back.");
                else cache.clear();
            });
        });
        String msg = "Rolling back " + w.getName() + " " + label + "...";
        plugin.getLogger().info(msg);
        return msg;
    }

    private boolean inArea(int x, int z) { return x >= minX && x <= maxX && z >= minZ && z <= maxZ; }

    void tick() {
        if (reading || (queue.isEmpty() && tiles.isEmpty() && things.isEmpty())) return;
        if (!queue.isEmpty()) {
            for (int n = 0; n < SECTIONS_PER_TICK && !queue.isEmpty(); n++) apply(queue.poll());
            return; // blocks first: the block entities need their blocks
        }
        for (int n = 0; n < 32 && !tiles.isEmpty(); n++) apply(tiles.poll());
        if (!tiles.isEmpty()) return;
        for (int n = 0; n < 16 && !things.isEmpty(); n++) apply(things.poll());
        if (!things.isEmpty()) return;
        tell("Rollback done: " + changed + " of " + total + " blocks put back, " + tilesChanged + " block contents, "
                + thingsBack + " mobs and things" + (thingsElsewhere > 0 ? " (" + thingsElsewhere
                + " more are in chunks another home runs: roll back there to put those back)" : "")
                + " (" + label + ", " + (System.currentTimeMillis() - started) / 1000 + " s).");
    }

    /** Put back what a block holds, if it differs, and share it like a player's change. */
    private void apply(Tile t) {
        Block b = t.world().getBlockAt(t.x(), t.y(), t.z());
        org.bukkit.block.BlockState st = b.getState();
        if (!(st instanceof org.bukkit.block.TileState)) return;
        Map<String, Object> nbt = new LinkedHashMap<>(t.nbt());
        for (String k : List.of("x", "y", "z", "id", "keepPacked")) nbt.remove(k);
        stripOwn(nbt); // this home's sync stamps stay as they are now
        boolean container = SharedContainers.inventory(b) != null;
        if (container && !nbt.containsKey("Items") && b.getState() instanceof org.bukkit.inventory.InventoryHolder) nbt.put("Items", new ArrayList<>());
        String before = describe(b, container);
        if (container) plugin.containers().capture(b, "rollback");
        run(t.world(), "data merge block " + t.x() + " " + t.y() + " " + t.z() + " " + snbt(nbt));
        String after = describe(b, container);
        if (before.equals(after)) return;
        tilesChanged++;
        if (plugin.debug) plugin.getLogger().info("rollback contents " + t.x() + " " + t.y() + " " + t.z() + ": " + before + " -> " + after);
        if (b.getState() instanceof org.bukkit.block.Sign) plugin.signs().send(b, null);
        else if (TileData.shares(b.getState())) plugin.tiles().send(b, null);
        // A container's items go out with the next tick's container changes (captured above).
    }

    /** Removes Dirtblock's own plugin values (sync stamps, copy marks) from backup NBT. */
    private static void stripOwn(Map<String, Object> nbt) {
        for (String key : List.of("BukkitValues", "PublicBukkitValues")) {
            if (!(nbt.get(key) instanceof Map<?, ?> bv)) continue;
            Map<String, Object> keep = new LinkedHashMap<>();
            for (Map.Entry<?, ?> en : bv.entrySet()) if (!String.valueOf(en.getKey()).startsWith("dirtblock:")) keep.put(String.valueOf(en.getKey()), en.getValue());
            if (keep.isEmpty()) nbt.remove(key); else nbt.put(key, keep);
        }
    }

    private static String describe(Block b, boolean container) {
        String data = TileData.read(b);
        if (data != null) data = data.replaceAll("\"dirtblock:[^\"]*\":\"[^\"]*\",?", "");
        if (b.getState() instanceof org.bukkit.block.Sign s) {
            StringBuilder sb = new StringBuilder();
            for (org.bukkit.block.sign.Side side : org.bukkit.block.sign.Side.values()) {
                var ss = s.getSide(side);
                sb.append(ss.lines()).append(ss.getColor()).append(ss.isGlowingText());
            }
            data = sb.append(s.isWaxed()).toString();
        }
        return (container ? SharedContainers.dump(b) : "") + "|" + data;
    }

    /** Summon a mob or thing of the backup again, if it is gone now and this home runs its chunk. */
    private void apply(Thing t) {
        if (t.uuid() != null && Bukkit.getEntity(t.uuid()) != null) return; // still here (perhaps moved off)
        org.bukkit.Location l = new org.bukkit.Location(t.world(), t.x(), t.y(), t.z());
        l.getChunk().load();
        if (t.uuid() != null && Bukkit.getEntity(t.uuid()) != null) return;
        if (!plugin.runners().runsHere(l)) { thingsElsewhere++; return; }
        Map<String, Object> nbt = new LinkedHashMap<>(t.nbt());
        for (String k : List.of("id", "Pos", "Motion")) nbt.remove(k);
        stripOwn(nbt); // this home's own marks (a copy of another home's mob, ...) do not come back with it
        int n = t.world().getEntities().size();
        run(t.world(), "summon " + t.id() + " " + t.x() + " " + t.y() + " " + t.z() + " " + snbt(nbt));
        if (t.world().getEntities().size() > n || (t.uuid() != null && Bukkit.getEntity(t.uuid()) != null)) {
            thingsBack++;
            if (plugin.debug) plugin.getLogger().info("rollback summoned " + t.id() + " at " + (int) t.x() + " " + (int) t.y() + " " + (int) t.z());
        }
    }

    private static void run(World w, String cmd) {
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "execute in " + w.getKey() + " run " + cmd);
    }

    private void apply(Section s) {
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(s.palette.length - 1));
        int perLong = 64 / bits;
        long mask = (1L << bits) - 1;
        int x0 = s.cx << 4, y0 = s.cy << 4, z0 = s.cz << 4;
        for (int i = 0; i < 4096; i++) {
            int x = x0 + (i & 15), z = z0 + ((i >> 4) & 15), y = y0 + (i >> 8);
            if (x < minX || x > maxX || z < minZ || z > maxZ) continue;
            if (y < s.world.getMinHeight() || y >= s.world.getMaxHeight()) continue;
            int idx = s.palette.length == 1 || s.data == null ? 0 : (int) ((s.data[i / perLong] >>> ((i % perLong) * bits)) & mask);
            if (idx >= s.palette.length || s.palette[idx] == null) continue;
            BlockData want = cache.computeIfAbsent(s.palette[idx], st -> {
                try {
                    return Bukkit.createBlockData(st);
                } catch (IllegalArgumentException ex) {
                    return null;
                }
            });
            if (want == null) continue;
            total++;
            Block b = s.world.getBlockAt(x, y, z);
            if (b.getBlockData().equals(want)) continue;
            if (plugin.debug) plugin.getLogger().info("rollback " + x + " " + y + " " + z + ": " + b.getBlockData().getAsString() + " -> " + want.getAsString());
            plugin.watcher().touch(b, null);
            SharedContainers.setQuietly(b, want);
            changed++;
        }
    }

    private void tell(String msg) {
        plugin.getLogger().info(msg);
        if (asker != null && !(asker instanceof org.bukkit.command.ConsoleCommandSender)) asker.sendMessage("[Dirtblock] " + msg);
    }

    static Path levelFolder(Path world) {
        for (Path p = world; p != null; p = p.getParent()) if (Files.exists(p.resolve("level.dat"))) return p;
        return world;
    }

    // ---- region files and NBT -------------------------------------------------------------

    /** One chunk's NBT from a region file in the zip (uncompressed), or null if it is not there. */
    private static byte[] readChunk(ZipFile zf, String prefix, int cx, int cz) throws IOException {
        ZipEntry e = zf.getEntry(prefix + "r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
        if (e == null) return null;
        byte[] region;
        try (InputStream in = zf.getInputStream(e)) {
            region = in.readAllBytes();
        }
        if (region.length < 8192) return null;
        int i = ((cx & 31) + (cz & 31) * 32) * 4;
        int offset = ((region[i] & 0xff) << 16) | ((region[i + 1] & 0xff) << 8) | (region[i + 2] & 0xff);
        if (offset == 0) return null;
        int pos = offset * 4096;
        if (pos + 5 > region.length) return null;
        int len = ((region[pos] & 0xff) << 24) | ((region[pos + 1] & 0xff) << 16) | ((region[pos + 2] & 0xff) << 8) | (region[pos + 3] & 0xff);
        int type = region[pos + 4] & 0xff;
        if (len < 1 || pos + 4 + len > region.length) return null;
        InputStream raw;
        if ((type & 128) != 0) {
            // Over size: the chunk is in its own file next to the region file, compressed the same way.
            ZipEntry big = zf.getEntry(prefix + "c." + cx + "." + cz + ".mcc");
            if (big == null) return null;
            raw = zf.getInputStream(big);
            type &= 127;
        } else {
            raw = new ByteArrayInputStream(region, pos + 5, len - 1);
        }
        InputStream in = switch (type) {
            case 1 -> new GZIPInputStream(raw);
            case 2 -> new InflaterInputStream(raw);
            case 3 -> raw;
            default -> throw new IOException("chunk compression " + type + " is not supported");
        };
        try (in) {
            return in.readAllBytes();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> root(byte[] nbt) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(nbt));
        byte type = in.readByte();
        if (type != 10) throw new IOException("chunk NBT does not start with a compound");
        in.readUTF();
        return (Map<String, Object>) read(in, (byte) 10);
    }

    @SuppressWarnings("unchecked")
    private static void things(World w, byte[] nbt, List<Thing> out) throws IOException {
        Object list = root(nbt).get("Entities");
        if (!(list instanceof List<?> l)) return;
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Object id = m.get("id");
            if (!(id instanceof String ids) || SKIP.contains(ids) || ids.contains("arrow") || ids.endsWith("trident")
                    || ids.endsWith("fireball") || ids.endsWith("_potion") || ids.endsWith("snowball") || ids.endsWith("egg")
                    || ids.endsWith("ender_pearl") || ids.endsWith("wither_skull") || ids.endsWith("shulker_bullet")
                    || ids.endsWith("llama_spit") || ids.endsWith("wind_charge")) continue;
            if (!(m.get("Pos") instanceof List<?> pos) || pos.size() != 3) continue;
            java.util.UUID u = null;
            if (m.get("UUID") instanceof int[] a && a.length == 4) {
                u = new java.util.UUID(((long) a[0] << 32) | (a[1] & 0xffffffffL), ((long) a[2] << 32) | (a[3] & 0xffffffffL));
            }
            out.add(new Thing(w, ids, u, ((Number) pos.get(0)).doubleValue(), ((Number) pos.get(1)).doubleValue(),
                    ((Number) pos.get(2)).doubleValue(), (Map<String, Object>) m));
        }
    }

    @SuppressWarnings("unchecked")
    private static void sections(World w, int cx, int cz, byte[] nbt, List<Section> out, List<Tile> tilesOut) throws IOException {
        Map<String, Object> root = root(nbt);
        if (root.get("block_entities") instanceof List<?> bes) {
            for (Object o : bes) {
                if (o instanceof Map<?, ?> be && be.get("x") instanceof Integer x && be.get("y") instanceof Integer y && be.get("z") instanceof Integer z) {
                    tilesOut.add(new Tile(w, x, y, z, (Map<String, Object>) be));
                }
            }
        }
        Object secs = root.get("sections");
        if (!(secs instanceof List<?> list)) return;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> sec)) continue;
            Object y = sec.get("Y");
            Object bs = sec.get("block_states");
            if (!(y instanceof Number) || !(bs instanceof Map<?, ?> states)) continue;
            Object pal = states.get("palette");
            if (!(pal instanceof List<?> pl) || pl.isEmpty()) continue;
            String[] palette = new String[pl.size()];
            for (int i = 0; i < pl.size(); i++) {
                // 26.3 writes a palette entry as a bare string, {"": name} or {id, properties};
                // older chunks use {Name, Properties}.
                if (pl.get(i) instanceof String str) { palette[i] = str; continue; }
                if (!(pl.get(i) instanceof Map<?, ?> entry)) continue;
                Object name = entry.get("Name");
                if (name == null) name = entry.get("id");
                if (name == null) name = entry.get("");
                if (name == null) continue;
                StringBuilder sb = new StringBuilder(String.valueOf(name));
                Object propsO = entry.get("Properties");
                if (propsO == null) propsO = entry.get("properties");
                if (propsO instanceof Map<?, ?> props && !props.isEmpty()) {
                    sb.append('[');
                    boolean first = true;
                    for (Map.Entry<?, ?> pe : props.entrySet()) {
                        if (!first) sb.append(',');
                        sb.append(pe.getKey()).append('=').append(pe.getValue());
                        first = false;
                    }
                    sb.append(']');
                }
                palette[i] = sb.toString();
            }
            long[] data = states.get("data") instanceof long[] d ? d : null;
            out.add(new Section(w, cx, ((Number) y).intValue(), cz, palette, data));
        }
    }

    /** NBT as read above, written as SNBT for a command. */
    static String snbt(Object o) {
        StringBuilder sb = new StringBuilder();
        snbt(o, sb);
        return sb.toString();
    }

    private static void snbt(Object o, StringBuilder sb) {
        switch (o) {
            case Byte b -> sb.append(b).append('b');
            case Short s -> sb.append(s).append('s');
            case Integer i -> sb.append(i);
            case Long l -> sb.append(l).append('L');
            case Float f -> sb.append(f).append('f');
            case Double d -> sb.append(d).append('d');
            case String s -> quote(s, sb);
            case byte[] a -> { sb.append("[B;"); for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(','); sb.append(a[i]).append('b'); } sb.append(']'); }
            case int[] a -> { sb.append("[I;"); for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(','); sb.append(a[i]); } sb.append(']'); }
            case long[] a -> { sb.append("[L;"); for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(','); sb.append(a[i]).append('L'); } sb.append(']'); }
            case List<?> l -> { sb.append('['); for (int i = 0; i < l.size(); i++) { if (i > 0) sb.append(','); snbt(l.get(i), sb); } sb.append(']'); }
            case Map<?, ?> m -> {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> en : m.entrySet()) {
                    if (!first) sb.append(',');
                    quote(String.valueOf(en.getKey()), sb);
                    sb.append(':');
                    snbt(en.getValue(), sb);
                    first = false;
                }
                sb.append('}');
            }
            default -> sb.append(o);
        }
    }

    private static void quote(String s, StringBuilder sb) {
        sb.append('"');
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        sb.append('"');
    }

    private static Object read(DataInputStream in, byte type) throws IOException {
        return switch (type) {
            case 1 -> in.readByte();
            case 2 -> in.readShort();
            case 3 -> in.readInt();
            case 4 -> in.readLong();
            case 5 -> in.readFloat();
            case 6 -> in.readDouble();
            case 7 -> {
                byte[] a = new byte[in.readInt()];
                in.readFully(a);
                yield a;
            }
            case 8 -> in.readUTF();
            case 9 -> {
                byte t = in.readByte();
                int n = in.readInt();
                List<Object> l = new ArrayList<>(Math.max(0, n));
                for (int i = 0; i < n; i++) l.add(read(in, t));
                yield l;
            }
            case 10 -> {
                Map<String, Object> m = new LinkedHashMap<>();
                for (byte t; (t = in.readByte()) != 0; ) {
                    String name = in.readUTF();
                    m.put(name, read(in, t));
                }
                yield m;
            }
            case 11 -> {
                int[] a = new int[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readInt();
                yield a;
            }
            case 12 -> {
                long[] a = new long[in.readInt()];
                for (int i = 0; i < a.length; i++) a[i] = in.readLong();
                yield a;
            }
            default -> throw new IOException("bad NBT tag " + type);
        };
    }
}
