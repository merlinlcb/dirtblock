package com.merlinlcb.dirtblock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Items that two players took at the same time. When the later taker still has the copy it is
 * removed ("removed"); when it was already used, both keep it ("kept"). Every one goes in
 * {@code dupes.log}, one line each: time, outcome, count, item, where, who, details.
 */
final class Dupes {
    private final DirtblockPlugin plugin;
    private final Path file;
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    long kept, removed;

    Dupes(DirtblockPlugin plugin, Path dir) {
        this.plugin = plugin;
        this.file = dir.resolve("dupes.log");
        try {
            if (Files.exists(file)) {
                for (String line : Files.readAllLines(file)) {
                    String[] f = line.split("\t");
                    if (f.length < 3) continue;
                    long n = Long.parseLong(f[2]);
                    if (f[1].equals("kept")) kept += n;
                    else if (f[1].equals("removed")) removed += n;
                }
            }
        } catch (IOException | NumberFormatException e) {
            plugin.getLogger().warning("Could not read " + file + ": " + e);
        }
    }

    void log(String outcome, int count, String item, String where, String who, String detail) {
        if (count <= 0) return;
        if (outcome.equals("kept")) kept += count;
        else if (outcome.equals("removed")) removed += count;
        String line = String.join("\t", Long.toString(System.currentTimeMillis()), outcome,
                Integer.toString(count), item, where, who, detail);
        try {
            Files.writeString(file, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not write " + file + ": " + e);
        }
        String msg = (outcome.equals("kept") ? "Duplicate kept: " : outcome.equals("removed") ? "Duplicate removed: " : outcome + ": ")
                + count + " " + item + " at " + where + " (" + who + "; " + detail + ")";
        plugin.getLogger().info(msg);
        recent.addFirst(msg);
        while (recent.size() > 50) recent.removeLast();
    }

    List<String> status(int n) {
        List<String> out = new ArrayList<>();
        out.add("Duplicates: " + kept + " item(s) kept by both players, " + removed + " removed from the later taker");
        int i = 0;
        for (String s : recent) {
            if (i++ >= n) break;
            out.add("  " + s);
        }
        return out;
    }
}
