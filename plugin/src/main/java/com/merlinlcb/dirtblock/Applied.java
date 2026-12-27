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

    synchronized Have have() {
        return Have.newBuilder().putAllSeen(upTo).build();
    }

    private void load() {
        if (!Files.exists(file)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(file)) {
            p.load(r);
            for (String home : p.stringPropertyNames()) upTo.put(home, Long.parseLong(p.getProperty(home)));
        } catch (IOException | NumberFormatException e) {
            log.warning("Could not read " + file + " (" + e + "); the sync service will replay everything");
            upTo.clear();
        }
    }

    void save() {
        Properties p = new Properties();
        synchronized (this) {
            upTo.forEach((home, seq) -> p.setProperty(home, Long.toString(seq)));
        }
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
