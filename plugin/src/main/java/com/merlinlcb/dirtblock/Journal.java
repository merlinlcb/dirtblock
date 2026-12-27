package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Stamp;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * A small file of tab-separated lines, appended to as things happen and flushed once a second, so
 * what was recorded in memory survives a crash (all but the last second). {@link #rewrite} replaces
 * it with the current state when it has grown.
 */
final class Journal {
    private final Path file;
    private final Logger log;
    private BufferedWriter out;
    int appended;

    Journal(Path file, Logger log) {
        this.file = file;
        this.log = log;
    }

    /** Every line so far, split on tabs. */
    List<String[]> load() {
        List<String[]> lines = new ArrayList<>();
        if (!Files.exists(file)) return lines;
        try {
            for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!l.isBlank()) lines.add(l.split("\t", -1));
            }
        } catch (IOException e) {
            log.warning("Could not read " + file + ": " + e);
        }
        return lines;
    }

    void add(String... fields) {
        try {
            if (out == null) {
                Files.createDirectories(file.getParent());
                out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            out.write(String.join("\t", fields));
            out.write('\n');
            appended++;
        } catch (IOException e) {
            log.warning("Could not write " + file + ": " + e);
        }
    }

    void flush() {
        if (out == null) return;
        try {
            out.flush();
        } catch (IOException e) {
            log.warning("Could not write " + file + ": " + e);
        }
    }

    /** Replace the file with these lines. */
    void rewrite(List<String> lines) {
        try {
            if (out != null) {
                out.close();
                out = null;
            }
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            appended = 0;
        } catch (IOException e) {
            log.warning("Could not write " + file + ": " + e);
        }
    }

    static String fmt(Stamp s) {
        return s == null ? "-" : s.getTimeMs() + "." + s.getCounter() + "@" + s.getHomeId();
    }

    static Stamp stamp(String s) {
        if (s.equals("-")) return null;
        int dot = s.indexOf('.'), at = s.indexOf('@');
        return Stamp.newBuilder().setTimeMs(Long.parseLong(s.substring(0, dot)))
                .setCounter(Integer.parseInt(s.substring(dot + 1, at))).setHomeId(s.substring(at + 1)).build();
    }

    static String b64(byte[] b) {
        return java.util.Base64.getEncoder().encodeToString(b);
    }

    static byte[] unb64(String s) {
        return java.util.Base64.getDecoder().decode(s);
    }
}
