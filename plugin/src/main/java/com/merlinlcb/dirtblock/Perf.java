package com.merlinlcb.dirtblock;

import org.bukkit.Bukkit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Numbers for tests and for hosts wondering whether more homes slow things down: how long this
 * home's own changes take to be saved by its sync service, how long other homes' changes take to
 * arrive, and how much of each tick goes to applying them. `/dirtblock perf` prints and resets them.
 */
final class Perf {
    private final List<Long> ack = new ArrayList<>();
    private final List<Long> arrive = new ArrayList<>();
    private long applyNanos, applyTicks, frames, maxApplyNanos;

    synchronized void acked(long ms) { if (ack.size() < 100_000) ack.add(ms); }

    synchronized void arrived(long ms) { if (arrive.size() < 100_000) arrive.add(ms); }

    synchronized void applied(long nanos, int n) {
        applyNanos += nanos;
        applyTicks++;
        frames += n;
        maxApplyNanos = Math.max(maxApplyNanos, nanos);
    }

    synchronized String report(int backlog) {
        String s = String.format("PERF mspt=%.2f tps=%.1f own=%s arrive=%s apply=%.3f/%.1fms frames=%d backlog=%d",
                Bukkit.getServer().getAverageTickTime(), Bukkit.getServer().getTPS()[0], pct(ack), pct(arrive),
                applyTicks == 0 ? 0 : applyNanos / 1e6 / applyTicks, maxApplyNanos / 1e6, frames, backlog);
        ack.clear();
        arrive.clear();
        applyNanos = applyTicks = frames = maxApplyNanos = 0;
        return s;
    }

    private static String pct(List<Long> v) {
        if (v.isEmpty()) return "-";
        List<Long> s = new ArrayList<>(v);
        Collections.sort(s);
        return s.get((s.size() - 1) / 2) + "/" + s.get((int) ((s.size() - 1) * 0.95)) + "/" + s.getLast();
    }
}
