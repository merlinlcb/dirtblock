package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.PlayerPose;
import com.merlinlcb.dirtblock.proto.PlayerPresence;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Which home runs each chunk: mobs, crops and machines there. The home of the nearest player
 * runs it and the others copy the result. Every home works this out from the player positions it
 * knows, so no vote or handover request is needed. Control moves only when another home's
 * player is clearly closer, so it does not flip back and forth.
 *
 * Homes can disagree for a moment (positions arrive late). Two homes that both run a chunk
 * notice when each other's mob lists arrive, and the one whose id sorts later yields. A home
 * that stops sending lists for a chunk it should run (it crashed, or its view differs) is passed
 * over after a few seconds, so somebody always runs it.
 */
final class Runners {
    /** A player farther than this from a chunk has no say in who runs it. */
    private static final double RANGE = 192;
    /** Control moves only when another home's player is this much closer. */
    private static final double MARGIN = 16;
    /** How long a computed choice lasts, in ticks. */
    private static final int RECOMPUTE = 20;
    /** No list from the chosen home for this long: pass it over, in ticks. */
    private static final int SILENT = 100;
    private static final int YIELD = 200;
    /** A home heard from within this many ticks is live; homes send a heartbeat every 40. */
    private static final int LIVE = 200;

    private final DirtblockPlugin plugin;

    record Key(World world, int x, int z) {
        static Key of(Location l) { return new Key(l.getWorld(), l.getBlockX() >> 4, l.getBlockZ() >> 4); }
        static Key of(Block b) { return new Key(b.getWorld(), b.getX() >> 4, b.getZ() >> 4); }
        static Key of(Chunk c) { return new Key(c.getWorld(), c.getX(), c.getZ()); }
    }

    private record Choice(String home, long at, long since) {}
    private record Yield(String home, long until) {}
    private record Pass(String home, long until) {}

    private final Map<Key, Choice> choices = new HashMap<>();
    private final Map<Key, Yield> yields = new HashMap<>();
    private final Map<Key, Pass> passed = new HashMap<>();
    /** Since when this home has run each chunk it runs (kept across recomputing). */
    private final Map<Key, Long> mine = new HashMap<>();
    /** When each other home was last heard from. */
    private final Map<String, Long> live = new HashMap<>();
    /** When another home last sent a list for a chunk. */
    private final Map<Key, Long> heard = new HashMap<>();

    /** Test helpers: points that count as players of this home, sent to the others like players. */
    private record Anchor(UUID id, String name, Location at) {}
    private final Map<String, Anchor> anchors = new LinkedHashMap<>();

    Runners(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    private String me() { return plugin.hlc().homeId(); }

    private static long now() { return Bukkit.getCurrentTick(); }

    boolean runsHere(Location l) { return me().equals(runner(Key.of(l))); }
    boolean runsHere(Block b) { return me().equals(runner(Key.of(b))); }
    boolean runsHere(Entity e) { return runsHere(e.getLocation()); }

    String runner(Key k) {
        long t = now();
        Yield y = yields.get(k);
        if (y != null) {
            if (y.until > t) {
                mine.remove(k);
                return y.home;
            }
            yields.remove(k);
        }
        Choice c = choices.get(k);
        if (c != null && t - c.at < RECOMPUTE) return c.home;
        String home = choose(k, c == null ? null : c.home);
        choices.put(k, new Choice(home, t, c != null && c.home.equals(home) ? c.since : t));
        if (home.equals(me())) mine.putIfAbsent(k, t); else mine.remove(k);
        return home;
    }

    private String choose(Key k, String current) {
        double cx = (k.x << 4) + 8, cz = (k.z << 4) + 8;
        Map<String, Double> best = new HashMap<>();
        Pass pass = passed.get(k);
        String skip = pass != null && pass.until > now() ? pass.home : null;
        for (Spot s : spots()) {
            if (s.world != k.world || s.home.equals(skip) || !isLive(s.home)) continue;
            double d = Math.hypot(s.x - cx, s.z - cz);
            if (d > RANGE) continue;
            best.merge(s.home, d, Math::min);
        }
        if (best.isEmpty()) return first(); // nobody near: one home must still run hoppers and farms
        String nearest = null;
        double nd = Double.MAX_VALUE;
        for (Map.Entry<String, Double> e : best.entrySet()) {
            double d = e.getValue();
            if (d < nd || (d == nd && e.getKey().compareTo(nearest) < 0)) {
                nearest = e.getKey();
                nd = d;
            }
        }
        if (current != null && best.containsKey(current) && best.get(current) <= nd + MARGIN) return current;
        return nearest;
    }

    /** Whether a player (or anchor) of that home is within range of the chunk, as this home knows. */
    private boolean near(Key k, String home) {
        double cx = (k.x << 4) + 8, cz = (k.z << 4) + 8;
        for (Spot s : spots()) {
            if (s.world == k.world && s.home.equals(home) && Math.hypot(s.x - cx, s.z - cz) <= RANGE) return true;
        }
        return false;
    }

    /** Nobody near: the live home whose id sorts first, so a forceloaded farm runs once. */
    private String first() {
        String f = me();
        for (String h : live.keySet()) if (isLive(h) && h.compareTo(f) < 0) f = h;
        return f;
    }

    private boolean isLive(String home) {
        if (home.equals(me())) return true;
        Long t = live.get(home);
        return t != null && now() - t < LIVE;
    }

    /** Anything from another home's runners (lists, heartbeats). */
    void alive(String home) {
        if (home.isEmpty() || home.equals(me())) return;
        Long was = live.put(home, now());
        if (was == null || now() - was >= LIVE) choices.clear(); // a home came back: choose again
    }

    record Spot(String home, World world, double x, double y, double z) {}

    List<Spot> spots() {
        List<Spot> out = new ArrayList<>();
        String me = me();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Location l = p.getLocation();
            out.add(new Spot(me, l.getWorld(), l.getX(), l.getY(), l.getZ()));
        }
        for (Anchor a : anchors.values()) out.add(new Spot(me, a.at.getWorld(), a.at.getX(), a.at.getY(), a.at.getZ()));
        for (RemotePlayers.Spot s : plugin.remote().spots()) out.add(new Spot(s.home(), s.world(), s.x(), s.y(), s.z()));
        return out;
    }

    /**
     * Another home sent its mob list for a chunk. If we run it too, the home whose id sorts
     * first keeps it. Returns whether this home still runs it.
     */
    boolean heardFrom(Key k, String home) {
        heard.put(k, now());
        if (!me().equals(runner(k))) return false;
        // A home with nobody near only runs it until it hears of the player who is: when one of
        // us has someone near and the other does not, the one with someone near keeps it.
        boolean mineNear = near(k, me()), theirsNear = near(k, home);
        if (mineNear && !theirsNear) return true;
        if (theirsNear && !mineNear) {
            yields.put(k, new Yield(home, now() + YIELD));
            return false;
        }
        if (home.compareTo(me()) < 0) {
            yields.put(k, new Yield(home, now() + YIELD));
            return false;
        }
        return true;
    }

    /** Every second: pass over homes that should run a loaded chunk here but send nothing for it. */
    void tick() {
        long t = now();
        String me = me();
        List<Key> silent = new ArrayList<>();
        for (Map.Entry<Key, Choice> e : choices.entrySet()) {
            Choice c = e.getValue();
            if (c.home.equals(me) || t - c.at > RECOMPUTE * 3 || t - c.since < SILENT) continue;
            Long h = heard.get(e.getKey());
            if (h == null || t - h > SILENT) {
                passed.put(e.getKey(), new Pass(c.home, t + YIELD * 3));
                silent.add(e.getKey());
            }
        }
        silent.forEach(choices::remove); // all at once: a home that went quiet ran them all
        choices.entrySet().removeIf(e -> t - e.getValue().at > RECOMPUTE * 10);
        mine.keySet().retainAll(choices.keySet());
        passed.values().removeIf(p -> p.until < t);
        heard.values().removeIf(h -> t - h > SILENT * 10);
        if (t % 40 == 0) {
            sendAnchors(false);
            plugin.link().send(Envelope.newBuilder().setMobs(com.merlinlcb.dirtblock.proto.Mobs.newBuilder()
                    .setRunBy(me)).build(), true);
        }
        if (live.values().removeIf(h -> t - h >= LIVE)) choices.clear(); // a home went quiet: choose again
    }

    /** How long this home has run the chunk, in ticks; 0 if it does not. */
    long mineFor(Key k) {
        if (!me().equals(runner(k))) return 0;
        Long since = mine.get(k);
        return since == null ? 0 : now() - since;
    }

    /** A home is gone for sure (its link closed or its game stopped): the chunks it ran, as we knew them. */
    java.util.Set<Key> homeGone(String home) {
        java.util.Set<Key> ran = new java.util.HashSet<>();
        choices.forEach((k, c) -> { if (c.home.equals(home)) ran.add(k); });
        choices.values().removeIf(c -> c.home.equals(home));
        yields.values().removeIf(y -> y.home.equals(home));
        live.remove(home);
        return ran;
    }

    // ---- test anchors -------------------------------------------------------------------

    String anchor(String name, Location at) {
        UUID id = UUID.nameUUIDFromBytes(("dirtblock-anchor:" + me() + ":" + name).getBytes(StandardCharsets.UTF_8));
        if (at == null) {
            Anchor a = anchors.remove(name);
            if (a == null) return "No anchor " + name;
            plugin.link().send(Envelope.newBuilder().setPresence(PlayerPresence.newBuilder()
                    .setPlayerId(Ids.bytes(a.id)).setName(name).setOnline(false)).build(), true);
            choices.clear();
            return "Removed anchor " + name;
        }
        anchors.put(name, new Anchor(id, name, at));
        choices.clear();
        sendAnchors(true);
        // The sync service fills in the home from the anchor's registration, which may land after
        // this first presence: say it again once that has gone out.
        Bukkit.getScheduler().runTaskLater(plugin, () -> sendAnchors(true), 60L);
        return "Anchor " + name + " at " + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ();
    }

    private void sendAnchors(boolean presence) {
        for (Anchor a : anchors.values()) {
            if (presence || now() % 400 == 0) {
                plugin.link().send(Envelope.newBuilder().setPresence(PlayerPresence.newBuilder()
                        .setPlayerId(Ids.bytes(a.id)).setName(a.name).setOnline(true)).build(), true);
            }
            plugin.link().send(Envelope.newBuilder().setPose(PlayerPose.newBuilder()
                    .setPlayerId(Ids.bytes(a.id)).setDimension(Ids.dimension(a.at.getWorld()))
                    .setX(a.at.getX()).setY(a.at.getY()).setZ(a.at.getZ()).setPose("STANDING")
                    .setTick(now())).build(), true);
        }
    }

    /** After the link (re)connects. */
    void resendAnchors() { sendAnchors(true); }

    List<String> status(Key k) {
        List<String> out = new ArrayList<>();
        out.add("RUNNER " + k.x + " " + k.z + " " + runner(k));
        return out;
    }
}
