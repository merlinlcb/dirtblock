package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Stamp;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * The same hybrid clock as the sync service: wall time in ms plus a counter. The game server
 * stamps its own changes with it, so each block knows the stamp of its last change at once. Every
 * stamp from another home is folded in, so a change made after seeing one is always later.
 */
final class Hlc {
    /** Time, then counter, then home id: the order every home settles clashes by. */
    static final Comparator<Stamp> ORDER = Comparator.comparingLong(Stamp::getTimeMs)
            .thenComparingInt(s -> s.getCounter()).thenComparing(Stamp::getHomeId);

    private final Path file;
    private final Logger log;
    private String homeId = "";
    private long timeMs;
    private int counter;

    Hlc(Path file, Logger log) {
        this.file = file;
        this.log = log;
        load();
    }

    /** This home's id, as the sync service says in its Hello. Empty until it first has. */
    synchronized String homeId() { return homeId; }

    synchronized void setHomeId(String id) { homeId = id; }

    synchronized Stamp now() {
        long wall = System.currentTimeMillis();
        if (wall > timeMs) {
            timeMs = wall;
            counter = 0;
        } else {
            counter++;
        }
        return Stamp.newBuilder().setTimeMs(timeMs).setCounter(counter).setHomeId(homeId).build();
    }

    synchronized void observe(Stamp s) {
        long wall = System.currentTimeMillis();
        long max = Math.max(wall, Math.max(timeMs, s.getTimeMs()));
        if (max == timeMs && max == s.getTimeMs()) counter = Math.max(counter, s.getCounter()) + 1;
        else if (max == timeMs) counter++;
        else if (max == s.getTimeMs()) counter = s.getCounter() + 1;
        else counter = 0;
        timeMs = max;
    }

    private void load() {
        if (!Files.exists(file)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(file)) {
            p.load(r);
            homeId = p.getProperty("home", "");
            timeMs = Long.parseLong(p.getProperty("time", "0"));
            counter = Integer.parseInt(p.getProperty("counter", "0"));
        } catch (IOException | NumberFormatException e) {
            log.warning("Could not read " + file + ": " + e);
        }
    }

    void save() {
        Properties p = new Properties();
        synchronized (this) {
            p.setProperty("home", homeId);
            p.setProperty("time", Long.toString(timeMs));
            p.setProperty("counter", Integer.toString(counter));
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp)) {
                p.store(w, "Dirtblock: this home's id and the last stamp it used");
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warning("Could not save " + file + ": " + e);
        }
    }
}
