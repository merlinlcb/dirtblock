package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.PluginNotice;
import com.merlinlcb.dirtblock.proto.PluginRequest;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * World copies for joining homes (docs/compaction.md, option B).
 *
 * <p>Making one (a host, asked by its sync service): the world is saved, saving pauses, and the
 * world folders plus the shared part of Dirtblock's own files are zipped off the main thread. The
 * sync service is told which changes from each home the saved world holds before the zip starts.
 *
 * <p>Putting one in place (a joining home): the sync service hands over the zip once it has it;
 * this server stops, and at its next start, before any world loads, the old world is moved into
 * {@code dirtblock-replaced-<time>/} (never deleted) and the copy is unpacked in its place.
 */
final class Snapshots {
    static final String INSTALL = "snapshot-install.properties";
    static final String GOT = "snapshot-got";
    static final String ZIP = "dirtblock-snapshot.zip";
    /** Dirtblock's own files that describe the shared world, not this home. */
    private static final Set<String> SHARED_FILES = Set.of("clock.properties", "items-gone.txt");
    private static final String SHARED_DIR = "players/";
    /** This home's own files about the old world: moved aside with it. */
    private static final List<String> OLD_FILES = List.of("clock.properties", "items-gone.txt", "players",
            "container-takes.txt", "drop-takes.txt", "nightly-chunks.txt", "applied.properties", "applied.properties.tmp");
    private static final DateTimeFormatter NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss");

    private final DirtblockPlugin plugin;
    private boolean making;

    Snapshots(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    void receive(PluginNotice n) {
        if (n.getMakeSnapshot()) make();
        if (!n.getInstallZip().isEmpty()) install(n.getInstallZip(), n.getInstallCoversMap());
    }

    private void request(PluginRequest.Builder r) {
        plugin.link().send(Envelope.newBuilder().setRequest(r).build(), false); // in order after the changes
    }

    /** Save the world and zip it. Runs on the main thread. */
    private void make() {
        if (making) return;
        if (!plugin.link().connected()) {
            plugin.getLogger().warning("World copy: the sync service is not connected; not made.");
            return;
        }
        making = true;
        long t0 = System.currentTimeMillis();
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-off");
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush"); // also sends waiting container changes
        // What the saved world holds from other homes; the sync service adds this home's own.
        String covers = plugin.applied().upTo().entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(","));
        request(PluginRequest.newBuilder().setKind("snapshotstart").setArg(covers));
        Path root = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        Path data = plugin.getDataFolder().toPath().toAbsolutePath().normalize();
        List<Path> folders = new ArrayList<>(Backups.worldFolders());
        folders.add(data);
        List<Path> outer = Backups.outer(folders);
        Path backups = plugin.backups().dir().toAbsolutePath().normalize();
        Path zip = root.resolve(ZIP);
        Logger log = plugin.getLogger();
        log.info("World copy: zipping the world for joining homes.");
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String failed = null;
            int files = 0;
            try {
                Path tmp = root.resolve(ZIP + ".tmp");
                files = Backups.zip(tmp, root, outer, f -> {
                    if (f.startsWith(backups)) return true;
                    if (!f.startsWith(data)) return false;
                    String rel = data.relativize(f).toString().replace('\\', '/');
                    return !(SHARED_FILES.contains(rel) || rel.startsWith(SHARED_DIR));
                }, log, "World copy");
                Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException | RuntimeException e) {
                failed = e.toString();
            }
            String f = failed;
            int n = files;
            Bukkit.getScheduler().runTask(plugin, () -> {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-on");
                making = false;
                if (f != null) {
                    log.warning("World copy FAILED: " + f);
                    request(PluginRequest.newBuilder().setKind("snapshotfailed").setArg(f));
                } else {
                    log.info("World copy zipped: " + n + " files in " + (System.currentTimeMillis() - t0) / 1000 + " s.");
                    request(PluginRequest.newBuilder().setKind("snapshotmade").setPath(zip.toString())
                            .setVersion(Bukkit.getMinecraftVersion()));
                }
            });
        });
    }

    /** The sync service has a world copy for this home: note it, and stop so the next start puts it in place. */
    private void install(String zip, Map<String, Long> covers) {
        // The sync service repeats the notice until it hears "snapshotgot"; this copy may be in place already.
        if (zip.equals(installed())) {
            request(PluginRequest.newBuilder().setKind("snapshotgot"));
            return;
        }
        Path f = plugin.getDataFolder().toPath().resolve(INSTALL);
        Properties p = new Properties();
        p.setProperty("zip", zip);
        covers.forEach((home, seq) -> p.setProperty("cover." + home, Long.toString(seq)));
        try {
            Files.createDirectories(f.getParent());
            try (Writer w = Files.newBufferedWriter(f)) {
                p.store(w, "Dirtblock: a world copy to put in place at the next start");
            }
        } catch (IOException e) {
            plugin.getLogger().severe("World copy: could not save " + f + ": " + e);
            return;
        }
        plugin.getLogger().warning("World copy downloaded: the server stops now, and puts the copy in place when it starts again.");
        Component msg = Component.text("This home is switching to the shared world. Back in a minute.");
        for (Player pl : Bukkit.getOnlinePlayers()) pl.kick(msg);
        // The start scripts start the game again when this file is there (as after an update).
        try {
            Files.write(Bukkit.getWorldContainer().toPath().resolve("dirtblock-restart"), new byte[0]);
        } catch (IOException e) {
            plugin.getLogger().warning("World copy: could not leave the restart marker; start the server again by hand: " + e);
        }
        Bukkit.getScheduler().runTaskLater(plugin, Bukkit::shutdown, 20);
    }

    /**
     * At start, before any world loads: put a downloaded world copy in place. The old world and
     * Dirtblock's files about it go into {@code dirtblock-replaced-<time>/}.
     */
    static void installAtStart(Path dataFolder, Path serverFolder, Logger log) {
        final Path data = dataFolder.toAbsolutePath().normalize();
        final Path root = serverFolder.toAbsolutePath().normalize();
        Path f = data.resolve(INSTALL);
        if (!Files.exists(f)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(f)) {
            p.load(r);
        } catch (IOException e) {
            log.severe("World copy: could not read " + f + ": " + e);
            return;
        }
        Path zip = Path.of(p.getProperty("zip", ""));
        Map<String, Long> covers = new TreeMap<>();
        for (String k : p.stringPropertyNames()) {
            if (k.startsWith("cover.")) covers.put(k.substring(6), Long.parseLong(p.getProperty(k)));
        }
        Path replaced = root.resolve("dirtblock-replaced-" + LocalDateTime.now().format(NAME));
        try (ZipFile z = new ZipFile(zip.toFile())) {
            // Check every name first: nothing may land outside the server folder.
            Set<String> tops = new TreeSet<>();
            int worldFiles = 0;
            for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (e.isDirectory()) continue;
                Path dest = target(root, data, name);
                if (dest == null) continue;
                if (!dest.startsWith(root)) throw new IOException("a zip entry points outside the server folder: " + name);
                if (!name.startsWith("plugins/")) {
                    tops.add(name.substring(0, name.indexOf('/') < 0 ? name.length() : name.indexOf('/')));
                    worldFiles++;
                }
            }
            if (worldFiles == 0 || tops.stream().anyMatch(t -> !Files.isDirectory(root.resolve(t)) && Files.exists(root.resolve(t)) || t.contains("..")))
                throw new IOException("the copy holds no world, or would replace a file that is not a world folder");
            // Move the old world and Dirtblock's files about it aside.
            Files.createDirectories(replaced);
            for (String t : tops) {
                if (Files.exists(root.resolve(t))) Files.move(root.resolve(t), replaced.resolve(t));
            }
            Path oldData = replaced.resolve("plugins-Dirtblock");
            for (String name : OLD_FILES) {
                if (Files.exists(data.resolve(name))) {
                    Files.createDirectories(oldData);
                    Files.move(data.resolve(name), oldData.resolve(name));
                }
            }
            int n = 0;
            for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                Path dest = target(root, data, e.getName());
                if (dest == null) continue;
                Files.createDirectories(dest.getParent());
                try (InputStream in = z.getInputStream(e)) {
                    Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                }
                n++;
            }
            // What the copy holds from each home. None of this home's own changes are known to be
            // in it, so they are all made again (each block and container skips what it holds).
            Properties a = new Properties();
            covers.forEach((home, seq) -> a.setProperty(home, Long.toString(seq)));
            a.setProperty("@own", "0:0");
            try (Writer w = Files.newBufferedWriter(data.resolve("applied.properties"))) {
                a.store(w, "Dirtblock: changes from each home already in this world (from the world copy).");
            }
            Files.delete(f);
            Files.writeString(data.resolve(GOT), zip.toString());
            log.warning("World copy put in place (" + n + " files). The old world is kept in " + replaced + ".");
        } catch (IOException | RuntimeException e) {
            log.severe("World copy could NOT be put in place: " + e + ". The old world, if it was moved, is in "
                    + replaced + ". Not trying again: " + f + " is renamed to " + INSTALL + ".failed.");
            try {
                Files.move(f, data.resolve(INSTALL + ".failed"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
            }
        }
    }

    /** Where a zip entry goes: world files under the server folder, the shared Dirtblock files into ours, the rest nowhere. */
    private static Path target(Path root, Path data, String name) {
        if (name.startsWith("/") || name.contains("\\") || name.contains(":")) return root.resolve("..").resolve(name); // refused by the caller
        if (name.startsWith("plugins/")) {
            String[] parts = name.split("/", 3);
            if (parts.length < 3 || !parts[1].equals("Dirtblock")) return null;
            String rel = parts[2];
            if (!(SHARED_FILES.contains(rel) || rel.startsWith(SHARED_DIR))) return null;
            Path dest = data.resolve(rel).normalize();
            return dest.startsWith(data) ? dest : root.resolve("..").resolve(name); // refused by the caller
        }
        return root.resolve(name).normalize();
    }

    /** After a start that put a copy in place: tell the sync service. The marker stays, naming the copy. */
    void startedUp() {
        if (installed() != null) request(PluginRequest.newBuilder().setKind("snapshotgot"));
    }

    /** The zip of the copy last put in place, or null. */
    private String installed() {
        try {
            return Files.readString(plugin.getDataFolder().toPath().resolve(GOT)).strip();
        } catch (IOException e) {
            return null;
        }
    }
}
