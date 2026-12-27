package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Have;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import java.util.logging.Logger;

/**
 * Which changes from other homes this world already holds: per home, every seq up to a number,
 * plus any later ones that arrived out of order. Sent to the sync service as {@code Have} when the
 * link comes up, so it replays only what is missing. Saved with the world, since it describes
 * what the world files contain.
 */
final class Applied {
    private final Path file;
    private final Logger log;
    private final Map<String, Long> upTo = new HashMap<>();
    private final Map<String, TreeSet<Long>> above = new HashMap<>();
    /** This home's own changes after this stamp are not in the saved world (set at each save). */
    private com.merlinlcb.dirtblock.proto.Stamp ownAfter;
    private boolean askedOwn;

    synchronized void ownSavedUpTo(com.merlinlcb.dirtblock.proto.Stamp s) {
        ownAfter = s;
    }

    Applied(Path file, Logger log) {
        this.file = file;
        this.log = log;
        load();
    }

    /** Record a change as applied. False if it already was: skip it. */
    synchronized boolean mark(String home, long seq) {
        long top = upTo.getOrDefault(home, 0L);
        if (seq <= top) return false;
        TreeSet<Long> later = above.computeIfAbsent(home, h -> new TreeSet<>());
        if (!later.add(seq)) return false;
        while (later.remove(top + 1)) top++;
        upTo.put(home, top);
        return true;
    }

    /** Every seq up to this, per home, is in the world (for a world copy). */
    synchronized Map<String, Long> upTo() {
        return new HashMap<>(upTo);
    }

    synchronized Have have() {
        Have.Builder h = Have.newBuilder().putAllSeen(upTo);
        // Only on the first link after starting: later links (the sync service restarted) find
        // this server's own changes still in its world.
        if (ownAfter != null && !askedOwn) h.setOwnAfter(ownAfter);
        askedOwn = true;
        return h.build();
    }

    private void load() {
        if (!Files.exists(file)) {
            // No save recorded yet (a new world, or the file was deleted): none of this home's own
            // changes are known to be in the world, so all of them are made again after a crash
            // (each container and block skips what it holds already).
            ownAfter = com.merlinlcb.dirtblock.proto.Stamp.newBuilder().setTimeMs(0).setCounter(0).build();
            return;
        }
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(file)) {
            p.load(r);
            for (String home : p.stringPropertyNames()) {
                if (home.equals("@own")) {
                    String[] f = p.getProperty(home).split(":");
                    ownAfter = com.merlinlcb.dirtblock.proto.Stamp.newBuilder()
                            .setTimeMs(Long.parseLong(f[0])).setCounter(Integer.parseInt(f[1])).build();
                } else {
                    upTo.put(home, Long.parseLong(p.getProperty(home)));
                }
            }
        } catch (IOException | NumberFormatException e) {
            log.warning("Could not read " + file + " (" + e + "); the sync service will replay everything");
            upTo.clear();
        }
    }

    /** What the last save recorded: written at the next one. */
    private Properties previous;

    private synchronized Properties snapshot() {
        Properties p = new Properties();
        upTo.forEach((home, seq) -> p.setProperty(home, Long.toString(seq)));
        if (ownAfter != null) p.setProperty("@own", ownAfter.getTimeMs() + ":" + ownAfter.getCounter());
        return p;
    }

    /**
     * At a world save. Chunks are written in the background after the save starts, and a crash
     * can stop them, so this writes what was applied as of the save before (each container
     * records what it holds and skips a change that arrives again).
     */
    void checkpoint() {
        Properties now = snapshot();
        if (previous != null) write(previous);
        previous = now;
    }

    /** At shutdown, when the whole world is saved after the plugins stop. */
    void save() {
        write(snapshot());
    }

    private void write(Properties p) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp)) {
                p.store(w, "Dirtblock: changes from each home already in this world. Delete to replay all.");
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warning("Could not save " + file + ": " + e);
        }
    }
}
