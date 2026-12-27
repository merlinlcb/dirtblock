package com.merlinlcb.dirtblock;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Each home's own nightly backup. A griefed area is copied to every home, so the copies at other
 * homes are not a backup; this is. At {@code backup-at} the worlds are saved, saving is paused, and
 * the world folders and Dirtblock's own files are zipped into {@code backup-dir} off the main
 * thread; then saving resumes. The newest {@code backup-keep} zips are kept.
 */
final class Backups {
    private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss");

    private final DirtblockPlugin plugin;
    private final boolean enabled;
    private final LocalTime at;
    private final int keep;
    private final Path dir;
    private final Path stateFile;
    private LocalDate last;
    private String lastResult = "";
    private volatile boolean running;
    private int ticks;

    Backups(DirtblockPlugin plugin) {
        this.plugin = plugin;
        this.enabled = plugin.getConfig().getBoolean("backup-enabled", true);
        LocalTime t;
        try {
            t = LocalTime.parse(plugin.getConfig().getString("backup-at", "04:30"));
        } catch (RuntimeException e) {
            plugin.getLogger().warning("backup-at must look like 04:30; using 04:30");
            t = LocalTime.of(4, 30);
        }
        this.at = t;
        this.keep = Math.max(1, plugin.getConfig().getInt("backup-keep", 7));
        this.dir = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize()
                .resolve(plugin.getConfig().getString("backup-dir", "backups")).normalize();
        this.stateFile = plugin.getDataFolder().toPath().resolve("backup.properties");
        Properties p = new Properties();
        try {
            if (Files.exists(stateFile)) {
                try (var in = Files.newInputStream(stateFile)) {
                    p.load(in);
                }
                last = LocalDate.parse(p.getProperty("last"));
                lastResult = p.getProperty("result", "");
            }
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("Could not read " + stateFile + ": " + e);
        }
        // First start: tonight's backup still runs, unless tonight's time has passed already.
        if (last == null) last = LocalTime.now().isBefore(at) ? LocalDate.now().minusDays(1) : LocalDate.now();
    }

    /** Called every tick; looks at the clock every ten seconds. */
    void tick() {
        if (!enabled || running || ++ticks % 200 != 0) return;
        LocalDateTime now = LocalDateTime.now();
        if (now.toLocalDate().equals(last) || now.toLocalTime().isBefore(at)) return;
        start();
    }

    /** Start a backup now; the message says what happens. */
    String start() {
        if (running) return "A backup is under way already.";
        running = true;
        last = LocalDate.now();
        saveState();
        long t0 = System.currentTimeMillis();
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-off");
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush");
        Path root = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        List<Path> found = new ArrayList<>(worldFolders());
        found.add(plugin.getDataFolder().toPath().toAbsolutePath().normalize());
        List<Path> folders = outer(found);
        Path zip = dir.resolve("dirtblock-" + LocalDateTime.now().format(NAME) + ".zip");
        String msg = "Backup started: " + zip;
        plugin.getLogger().info(msg);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String result;
            try {
                Files.createDirectories(dir);
                Path tmp = dir.resolve(zip.getFileName() + ".tmp");
                int files = write(tmp, root, folders);
                Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                prune();
                result = "Backup saved: " + zip + " (" + files + " files, " + (Files.size(zip) >> 20) + " MB, "
                        + (System.currentTimeMillis() - t0) / 1000 + " s).";
            } catch (IOException | RuntimeException e) {
                result = "Backup FAILED: " + e;
            }
            String r = result;
            Bukkit.getScheduler().runTask(plugin, () -> {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-on");
                lastResult = r;
                running = false;
                saveState();
                if (r.contains("FAILED")) plugin.getLogger().warning(r);
                else plugin.getLogger().info(r);
            });
        });
        return msg;
    }

    /** The folder with level.dat that holds this world (its dimension folder may be inside it). */
    static Path levelFolder(Path world) {
        for (Path p = world; p != null; p = p.getParent()) if (Files.exists(p.resolve("level.dat"))) return p;
        return world;
    }

    /** Every world's level folder, outer ones only (a dimension folder may sit inside another). */
    static List<Path> worldFolders() {
        List<Path> found = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) found.add(levelFolder(w.getWorldFolder().toPath().toAbsolutePath().normalize()));
        return outer(found);
    }

    static List<Path> outer(List<Path> found) {
        return found.stream().distinct().filter(f -> found.stream().noneMatch(o -> !o.equals(f) && f.startsWith(o))).toList();
    }

    private int write(Path tmp, Path root, List<Path> folders) throws IOException {
        return zip(tmp, root, folders, f -> f.startsWith(dir), plugin.getLogger(), "Backup");
    }

    /**
     * Zip the files in these folders, named by their path from {@code root} (or from the folder's
     * parent, for a folder outside it). Skips session.lock and whatever {@code skip} says.
     */
    static int zip(Path tmp, Path root, List<Path> folders, java.util.function.Predicate<Path> skip, java.util.logging.Logger log, String what) throws IOException {
        int n = 0;
        try (OutputStream out = Files.newOutputStream(tmp); ZipOutputStream z = new ZipOutputStream(out)) {
            for (Path folder : folders) {
                if (!Files.isDirectory(folder)) continue;
                List<Path> all;
                try (Stream<Path> s = Files.walk(folder)) {
                    all = s.filter(Files::isRegularFile).sorted().toList();
                }
                for (Path f : all) {
                    if (skip.test(f) || f.getFileName().toString().equals("session.lock")) continue;
                    String name = (f.startsWith(root) ? root.relativize(f) : folder.getParent().relativize(f)).toString().replace('\\', '/');
                    z.putNextEntry(new ZipEntry(name));
                    try {
                        Files.copy(f, z);
                    } catch (IOException e) {
                        log.warning(what + ": skipped " + f + ": " + e);
                    }
                    z.closeEntry();
                    n++;
                }
            }
        }
        return n;
    }

    private void prune() throws IOException {
        List<Path> zips;
        try (Stream<Path> s = Files.list(dir)) {
            zips = s.filter(p -> {
                String f = p.getFileName().toString();
                return f.startsWith("dirtblock-") && f.endsWith(".zip");
            }).sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
        for (int i = 0; i < zips.size() - keep; i++) Files.deleteIfExists(zips.get(i));
    }

    private void saveState() {
        Properties p = new Properties();
        if (last != null) p.setProperty("last", last.toString());
        p.setProperty("result", lastResult);
        try (var out = Files.newOutputStream(stateFile)) {
            p.store(out, "Dirtblock nightly backup");
        } catch (IOException e) {
            plugin.getLogger().warning("Could not write " + stateFile + ": " + e);
        }
    }

    Path dir() {
        return dir;
    }

    String status() {
        if (!enabled) return "Backups: off (backup-enabled: false)";
        if (running) return "Backup under way";
        return "Backups at " + at + " into " + dir + ", keeping " + keep + "; last " + last
                + (lastResult.isEmpty() ? "" : ": " + lastResult);
    }
}
