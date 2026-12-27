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
 * Block contents (chest items, sign text) are not put back.
 */
final class Rollback {
    private static final int SECTIONS_PER_TICK = 8;

    private record Section(World world, int cx, int cy, int cz, String[] palette, long[] data) {}

    private final DirtblockPlugin plugin;
    private final ArrayDeque<Section> queue = new ArrayDeque<>();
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
        return reading || !queue.isEmpty();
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
        changed = 0; total = 0;
        started = System.currentTimeMillis();
        label = minX + ".." + maxX + ", " + minZ + ".." + maxZ + " from " + zip.getFileName();
        reading = true;
        Path zipF = zip;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<Section> found = new ArrayList<>();
            String err = null;
            int missing = 0;
            try (ZipFile zf = new ZipFile(zipF.toFile())) {
                for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
                    for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                        ZipEntry e = zf.getEntry(regionPrefix + "r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
                        byte[] chunk = e == null ? null : readChunk(zf, e, cx, cz);
                        if (chunk == null) {
                            missing++;
                            continue;
                        }
                        sections(w, cx, cz, chunk, found);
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
                if (queue.isEmpty()) tell("Rollback: nothing to put back.");
                else cache.clear();
            });
        });
        String msg = "Rolling back " + w.getName() + " " + label + "...";
        plugin.getLogger().info(msg);
        return msg;
    }

    void tick() {
        if (queue.isEmpty()) return;
        for (int n = 0; n < SECTIONS_PER_TICK && !queue.isEmpty(); n++) apply(queue.poll());
        if (queue.isEmpty()) {
            tell("Rollback done: " + changed + " of " + total + " blocks put back (" + label + ", "
                    + (System.currentTimeMillis() - started) / 1000 + " s).");
        }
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
    private static byte[] readChunk(ZipFile zf, ZipEntry e, int cx, int cz) throws IOException {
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
        if (len < 1 || pos + 4 + len > region.length || (type & 128) != 0) return null; // over-size chunks live in .mcc files; not read
        InputStream raw = new ByteArrayInputStream(region, pos + 5, len - 1);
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
    private static void sections(World w, int cx, int cz, byte[] nbt, List<Section> out) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(nbt));
        byte type = in.readByte();
        if (type != 10) throw new IOException("chunk NBT does not start with a compound");
        in.readUTF();
        Map<String, Object> root = (Map<String, Object>) read(in, (byte) 10);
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
