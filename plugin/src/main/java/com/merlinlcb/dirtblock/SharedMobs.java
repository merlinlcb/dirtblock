package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.merlinlcb.dirtblock.proto.ChunkMobs;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.MobGone;
import com.merlinlcb.dirtblock.proto.MobState;
import com.merlinlcb.dirtblock.proto.Mobs;
import io.papermc.paper.entity.TeleportFlag;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Wither;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityDropItemEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Mobs are run by the home that runs their chunk (Runners). The others keep copies with the
 * same id, frozen (no AI, no damage, no drops), and follow the runner: where each mob is, its
 * health, and now and then the whole mob, so a home that lacks one can make it.
 *
 * A mob that walks into a chunk another home runs is handed over: the whole mob goes with it,
 * and the new home continues from there. When control of a chunk moves (another player is now
 * closer, or the home that ran it went away), the new home continues from its copies.
 */
final class SharedMobs implements Listener {
    private static final int POSE_EVERY = 3;
    private static final int LIST_EVERY = 20;
    /** Each mob is sent whole this often, in ticks, so a home without it can make it. */
    private static final int FULL_EVERY = 200;
    /** Positions of mobs that did not move are sent again this often, for homes that just joined. */
    private static final int REFRESH = 100;
    /** A mob just handed over is not removed for missing from a list this long, in ticks. */
    private static final int GRACE = 100;
    private static final int MAX_DATA_PER_FRAME = 48;
    /**
     * A home that just took a chunk (or just loaded it, or just connected) waits this long before
     * its mobs there move: the home that ran it sends its mobs as they are now, and its last list
     * removes copies here that are out of date (saved before a crash, killed there since).
     */
    private static final int SETTLE = 60;
    /** Spawning these here is left to the home that runs the chunk. */
    private static final Set<SpawnReason> RUNNER_ONLY = EnumSet.of(
            SpawnReason.NATURAL, SpawnReason.SPAWNER, SpawnReason.TRIAL_SPAWNER, SpawnReason.PATROL,
            SpawnReason.RAID, SpawnReason.REINFORCEMENTS, SpawnReason.VILLAGE_DEFENSE,
            SpawnReason.VILLAGE_INVASION, SpawnReason.JOCKEY, SpawnReason.MOUNT, SpawnReason.SLIME_SPLIT,
            SpawnReason.BEEHIVE, SpawnReason.NETHER_PORTAL, SpawnReason.SILVERFISH_BLOCK,
            SpawnReason.LIGHTNING, SpawnReason.FROZEN, SpawnReason.DROWNED,
            SpawnReason.INFECTION, SpawnReason.CURED, SpawnReason.METAMORPHOSIS,
            SpawnReason.OCELOT_BABY, SpawnReason.BREEDING, SpawnReason.DUPLICATION, SpawnReason.SPELL,
            SpawnReason.PIGLIN_ZOMBIFIED, SpawnReason.EXPLOSION);

    private final DirtblockPlugin plugin;
    private final Runners runners;
    private final NamespacedKey copyKey;

    private record Sent(double x, double y, double z, float yaw, float pitch, float health, long tick) {}
    private final Map<UUID, Sent> lastSent = new HashMap<>();
    private final Map<UUID, Long> lastFull = new HashMap<>();
    /** Mobs handed to another home, and when. */
    private final Map<UUID, Long> handed = new HashMap<>();
    /** Mobs a player changed here: sent whole, for the others to take. */
    private final Set<UUID> dirty = new HashSet<>();
    /** Copies dying on the runner's word: they drop nothing here. */
    private final Set<UUID> dying = new HashSet<>();
    private final Map<World, List<MobGone>> gone = new HashMap<>();
    private boolean spawning;
    private boolean wasConnected;
    private long connectedAt;
    /** When each chunk's entities were loaded here. */
    private final Map<Runners.Key, Long> loadedAt = new HashMap<>();
    /** Chunks listed in the last round: one no longer ours gets a last list. */
    private Set<Runners.Key> ranLast = new HashSet<>();
    long spawned, handedOver, takenOver, removedByList;

    SharedMobs(DirtblockPlugin plugin, Runners runners) {
        this.plugin = plugin;
        this.runners = runners;
        this.copyKey = new NamespacedKey(plugin, "copy");
    }

    private String me() { return plugin.hlc().homeId(); }

    static boolean shared(Entity e) {
        return e instanceof Mob && !(e instanceof EnderDragon) && !(e instanceof Wither)
                && !e.getScoreboardTags().contains(RemotePlayers.TAG);
    }

    boolean isCopy(Entity e) {
        return e.getPersistentDataContainer().has(copyKey, PersistentDataType.BYTE);
    }

    private void freeze(Mob m) {
        if (isCopy(m)) return;
        m.getPersistentDataContainer().set(copyKey, PersistentDataType.BYTE, (byte) 1);
        m.setAware(false);
        m.setTarget(null);
    }

    private void unfreeze(Mob m) {
        if (!isCopy(m)) return;
        m.getPersistentDataContainer().remove(copyKey);
        m.setAware(true);
        takenOver++;
    }

    // ---- this home runs: send ------------------------------------------------------------

    private boolean started;

    void tick(long t) {
        if (!started) {
            // Spawn and forceloaded chunks load their mobs before the plugin is enabled, so no
            // load event reached us for them: freeze them now, like any other freshly loaded mob.
            started = true;
            for (World w : Bukkit.getWorlds()) {
                for (org.bukkit.Chunk c : w.getLoadedChunks()) loadedAt.put(Runners.Key.of(c), t);
                for (Entity en : w.getEntities()) if (shared(en)) freeze((Mob) en);
            }
        }
        if (t % POSE_EVERY != 0) return;
        boolean lists = t % LIST_EVERY == 0;
        String me = me();
        boolean connected = plugin.link().connected();
        if (connected && !wasConnected) connectedAt = t;
        wasConnected = connected;
        if (me.isEmpty() || !connected) return;
        for (World w : Bukkit.getWorlds()) {
            List<MobState> states = new ArrayList<>();
            Map<Runners.Key, List<ByteString>> listed = lists ? new HashMap<>() : null;
            for (Mob m : w.getEntitiesByClass(Mob.class)) {
                if (!shared(m) || !m.isValid()) continue;
                UUID id = m.getUniqueId();
                Runners.Key k = Runners.Key.of(m.getLocation());
                String r = runners.runner(k);
                if (r.equals(me)) {
                    if (isCopy(m)) {
                        if (!settled(k, t)) continue; // wait for the last runner's word
                        unfreeze(m); // control moved here: carry on from the copy
                    }
                    MobState s = state(m, t);
                    if (s != null) states.add(s);
                    if (listed != null) listed.computeIfAbsent(k, x -> new ArrayList<>()).add(Ids.bytes(id));
                } else if (!isCopy(m)) {
                    // Ran here until now, or a player here made it: the home running that chunk takes it.
                    freeze(m);
                    byte[] data = serialize(m);
                    if (data == null) continue;
                    states.add(pose(m).setData(ByteString.copyFrom(data)).setTo(r).setTick(t).build());
                    handed.put(id, t);
                    lastSent.remove(id);
                    lastFull.remove(id);
                    handedOver++;
                }
            }
            List<ChunkMobs> chunkLists = new ArrayList<>();
            if (listed != null) {
                Set<Runners.Key> ran = new HashSet<>();
                for (Chunk c : w.getLoadedChunks()) {
                    if (!c.isEntitiesLoaded()) continue;
                    Runners.Key k = Runners.Key.of(c);
                    if (runners.runner(k).equals(me)) {
                        if (!settled(k, t)) continue;
                        ran.add(k);
                        chunkLists.add(ChunkMobs.newBuilder().setX(c.getX()).setZ(c.getZ())
                                .addAllMobIds(listed.getOrDefault(k, List.of())).build());
                    } else if (ranLast.contains(k)) {
                        // Ours until now: what it held as we let go is the truth for the next runner.
                        ChunkMobs.Builder last = ChunkMobs.newBuilder().setX(c.getX()).setZ(c.getZ()).setLast(true);
                        for (Entity e : c.getEntities()) if (shared(e)) last.addMobIds(Ids.bytes(e.getUniqueId()));
                        chunkLists.add(last.build());
                    }
                }
                ranLast.removeIf(k -> k.world() == w);
                ranLast.addAll(ran);
            }
            List<MobGone> g = gone.remove(w);
            send(w, states, chunkLists, g == null ? List.of() : g);
        }
        if (t % 200 == 0) {
            lastSent.keySet().removeIf(id -> Bukkit.getEntity(id) == null);
            lastFull.keySet().retainAll(lastSent.keySet());
            handed.values().removeIf(at -> t - at > GRACE);
        }
    }

    /** Whether this home may run its mobs in a chunk it runs. */
    private boolean settled(Runners.Key k, long t) {
        if (t - connectedAt < SETTLE * 2) return false;
        Long loaded = loadedAt.get(k);
        if (loaded != null && t - loaded < SETTLE) return false;
        return runners.mineFor(k) >= SETTLE;
    }

    /**
     * Mobs loaded from disk may be out of date: another home may have run them since. They start
     * as copies; the home that runs the chunk sends them as they are, or they carry on from here
     * once this home has run the chunk for a moment.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(org.bukkit.event.world.EntitiesLoadEvent e) {
        loadedAt.put(Runners.Key.of(e.getChunk()), (long) Bukkit.getCurrentTick());
        for (Entity en : e.getEntities()) if (shared(en)) freeze((Mob) en);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesUnload(org.bukkit.event.world.EntitiesUnloadEvent e) {
        loadedAt.remove(Runners.Key.of(e.getChunk()));
        ranLast.remove(Runners.Key.of(e.getChunk()));
    }

    private void send(World w, List<MobState> states, List<ChunkMobs> lists, List<MobGone> g) {
        if (states.isEmpty() && lists.isEmpty() && g.isEmpty()) return;
        Mobs.Builder b = Mobs.newBuilder().setRunBy(me()).setDimension(Ids.dimension(w)).addAllLists(lists).addAllGone(g);
        int withData = 0;
        for (MobState s : states) {
            if (!s.getData().isEmpty() && ++withData > MAX_DATA_PER_FRAME) {
                plugin.link().send(Envelope.newBuilder().setMobs(b).build(), true);
                b = Mobs.newBuilder().setRunBy(me()).setDimension(Ids.dimension(w));
                withData = 1;
            }
            b.addMobs(s);
        }
        plugin.link().send(Envelope.newBuilder().setMobs(b).build(), true);
    }

    private static MobState.Builder pose(Mob m) {
        Location l = m.getLocation();
        return MobState.newBuilder().setMobId(Ids.bytes(m.getUniqueId()))
                .setX(l.getX()).setY(l.getY()).setZ(l.getZ())
                .setYaw(l.getYaw()).setPitch(l.getPitch()).setHeadYaw(m.getBodyYaw())
                .setHealth((float) m.getHealth());
    }

    /** What to send about a mob this home runs: null if nothing changed. */
    private MobState state(Mob m, long t) {
        UUID id = m.getUniqueId();
        MobState.Builder b = pose(m).setTick(t);
        Sent prev = lastSent.get(id);
        Long full = lastFull.get(id);
        boolean push = dirty.remove(id);
        // Spread the whole-mob sends over time, so a herd does not go at once.
        boolean wantFull = push || full == null || t - full >= FULL_EVERY + (id.hashCode() & 63);
        boolean moved = prev == null
                || Math.abs(prev.x - b.getX()) > 0.01 || Math.abs(prev.y - b.getY()) > 0.01 || Math.abs(prev.z - b.getZ()) > 0.01
                || Math.abs(prev.yaw - b.getYaw()) > 2 || Math.abs(prev.pitch - b.getPitch()) > 2
                || prev.health != b.getHealth() || t - prev.tick >= REFRESH;
        if (!moved && !wantFull) return null;
        if (wantFull) {
            byte[] data = serialize(m);
            if (data != null) {
                b.setData(ByteString.copyFrom(data)).setPushed(push);
                lastFull.put(id, t);
            }
        }
        lastSent.put(id, new Sent(b.getX(), b.getY(), b.getZ(), b.getYaw(), b.getPitch(), b.getHealth(), t));
        return b.build();
    }

    private byte[] serialize(Mob m) {
        try {
            return Bukkit.getUnsafe().serializeEntity(m);
        } catch (RuntimeException e) {
            if (plugin.debug) plugin.getLogger().info("Could not save mob " + m.getUniqueId() + ": " + e);
            return null;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRemove(EntityRemoveEvent e) {
        if (!shared(e.getEntity())) return;
        UUID id = e.getEntity().getUniqueId();
        dying.remove(id);
        switch (e.getCause()) {
            case UNLOAD, PLUGIN -> { return; } // still there; or removed by us on another home's word
            default -> {}
        }
        if (isCopy(e.getEntity()) || !runners.runsHere(e.getEntity())) return;
        lastSent.remove(id);
        lastFull.remove(id);
        gone.computeIfAbsent(e.getEntity().getWorld(), w -> new ArrayList<>()).add(MobGone.newBuilder()
                .setMobId(Ids.bytes(id)).setDied(e.getCause() == EntityRemoveEvent.Cause.DEATH).build());
    }

    /** A player here changed a mob (sheared, named, fed, leashed, traded): send it whole. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEntityEvent e) {
        Entity ent = e.getRightClicked();
        if (!shared(ent)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!ent.isValid() || !(ent instanceof Mob m)) return;
            if (!isCopy(m)) {
                dirty.add(m.getUniqueId());
                return;
            }
            byte[] data = serialize(m);
            if (data == null) return;
            String to = runners.runner(Runners.Key.of(m.getLocation()));
            send(m.getWorld(), List.of(pose(m).setData(ByteString.copyFrom(data)).setPushed(true).setTo("")
                    .setTick(Bukkit.getCurrentTick()).build()), List.of(), List.of());
            if (plugin.debug) plugin.getLogger().info("pushed " + m.getUniqueId() + " to " + to);
        }, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMobPickup(EntityPickupItemEvent e) {
        if (shared(e.getEntity()) && !isCopy(e.getEntity())) dirty.add(e.getEntity().getUniqueId());
    }

    // ---- copies here: keep them still -----------------------------------------------------

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSpawn(CreatureSpawnEvent e) {
        if (spawning || !shared(e.getEntity())) return;
        if (RUNNER_ONLY.contains(e.getSpawnReason()) && !runners.runsHere(e.getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyPickup(EntityPickupItemEvent e) {
        if (isCopy(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyDrop(EntityDropItemEvent e) {
        if (isCopy(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyTransform(EntityTransformEvent e) {
        if (isCopy(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyCombust(EntityCombustEvent e) {
        if (isCopy(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyTarget(EntityTargetEvent e) {
        if (isCopy(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyChangeBlock(EntityChangeBlockEvent e) {
        if (isCopy(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(EntityDeathEvent e) {
        if (!dying.contains(e.getEntity().getUniqueId()) && !isCopy(e.getEntity())) return;
        e.getDrops().clear();
        e.setDroppedExp(0);
    }

    // ---- another home runs: follow it -----------------------------------------------------

    void receive(Mobs ms) {
        String from = ms.getRunBy();
        if (from.equals(me())) return;
        runners.alive(from);
        if (ms.getDimension().isEmpty()) return; // a heartbeat
        World w = Ids.world(ms.getDimension());
        if (w == null) return;
        for (MobState s : ms.getMobsList()) {
            try {
                follow(w, from, s);
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Could not follow mob " + Ids.uuid(s.getMobId()) + ": " + e);
            }
        }
        for (ChunkMobs cl : ms.getListsList()) list(w, from, cl);
        for (MobGone g : ms.getGoneList()) {
            Entity e = Bukkit.getEntity(Ids.uuid(g.getMobId()));
            if (!(e instanceof Mob m) || !isCopy(m)) continue;
            if (g.getDied()) {
                dying.add(m.getUniqueId());
                m.setHealth(0); // the death animation; onDeath drops nothing
            } else {
                m.remove();
            }
        }
    }

    private void follow(World w, String from, MobState s) {
        UUID id = Ids.uuid(s.getMobId());
        if (id == null) return;
        Entity e = Bukkit.getEntity(id);
        if (e != null && !(e instanceof Mob)) return;
        Mob m = (Mob) e;
        Location loc = new Location(w, s.getX(), s.getY(), s.getZ(), s.getYaw(), s.getPitch());
        if (!w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)
                || !w.getChunkAt(loc.getBlockX() >> 4, loc.getBlockZ() >> 4).isEntitiesLoaded()) {
            if (m != null && isCopy(m)) m.remove(); // nobody here sees that spot
            return;
        }
        Runners.Key k = Runners.Key.of(loc);
        if (s.getTo().equals(me())) {
            // Handed to this home: the whole mob, as it was there.
            m = replace(m, s, w, loc);
            if (m != null && runners.runsHere(loc)) unfreeze(m);
            return;
        }
        if (s.getPushed() && s.getTo().isEmpty() && m != null && !isCopy(m)) {
            // A player there changed our mob: take their version and keep running it.
            replace(m, s, w, loc);
            return;
        }
        if (m != null && !isCopy(m)) {
            if (runners.runsHere(loc) && runners.heardFrom(k, from)) return; // ours: they will yield
            freeze(m);
        }
        if (m == null) {
            if (s.getData().isEmpty()) return; // the whole mob comes soon
            m = spawnCopy(s, w, loc);
            if (m == null) return;
            spawned++;
        } else if (s.getPushed() && !s.getData().isEmpty()) {
            m = replace(m, s, w, loc);
            if (m == null) return;
        }
        Location at = m.getLocation();
        if (at.getWorld() != w || at.distanceSquared(loc) > 1e-4
                || Math.abs(at.getYaw() - loc.getYaw()) > 1 || Math.abs(at.getPitch() - loc.getPitch()) > 1) {
            m.teleport(loc, TeleportFlag.EntityState.RETAIN_PASSENGERS, TeleportFlag.EntityState.RETAIN_VEHICLE);
        }
        m.setBodyYaw(s.getHeadYaw());
        double max = m.getAttribute(Attribute.MAX_HEALTH) == null ? 20 : m.getAttribute(Attribute.MAX_HEALTH).getValue();
        double h = Math.min(s.getHealth(), max);
        if (h > 0 && Math.abs(m.getHealth() - h) > 0.01) {
            if (h < m.getHealth()) m.playHurtAnimation(0);
            m.setHealth(h);
        }
    }

    /** Remove copies the runner no longer has in that chunk. */
    private void list(World w, String from, ChunkMobs cl) {
        Runners.Key k = new Runners.Key(w, cl.getX(), cl.getZ());
        if (!cl.getLast() && runners.heardFrom(k, from)) return; // we run it; they yield
        if (!w.isChunkLoaded(cl.getX(), cl.getZ())) return;
        Chunk c = w.getChunkAt(cl.getX(), cl.getZ());
        if (!c.isEntitiesLoaded()) return;
        Set<UUID> ids = new HashSet<>();
        for (ByteString b : cl.getMobIdsList()) ids.add(Ids.uuid(b));
        long t = Bukkit.getCurrentTick();
        for (Entity e : c.getEntities()) {
            if (!shared(e) || !isCopy(e) || ids.contains(e.getUniqueId())) continue;
            Long at = handed.get(e.getUniqueId());
            if (at != null && t - at < GRACE) continue;
            e.remove();
            removedByList++;
        }
    }

    private Mob replace(Mob m, MobState s, World w, Location loc) {
        if (s.getData().isEmpty()) return m;
        if (m != null) m.remove();
        Mob made = spawnCopy(s, w, loc);
        if (made == null && m != null) plugin.getLogger().warning("Lost mob " + s + " while replacing it");
        return made;
    }

    private Mob spawnCopy(MobState s, World w, Location loc) {
        Entity e;
        try {
            e = Bukkit.getUnsafe().deserializeEntity(s.getData().toByteArray(), w, true, false);
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Could not make mob " + Ids.uuid(s.getMobId()) + ": " + ex);
            return null;
        }
        if (!(e instanceof Mob m)) return null;
        m.getPersistentDataContainer().set(copyKey, PersistentDataType.BYTE, (byte) 1);
        m.setAware(false);
        spawning = true;
        try {
            if (!m.spawnAt(loc, SpawnReason.CUSTOM)) return null;
        } finally {
            spawning = false;
        }
        return m;
    }

    /** Test helper: every shared mob here, one line each. */
    List<String> list() {
        List<String> out = new java.util.ArrayList<>();
        for (World w : Bukkit.getWorlds()) {
            for (Mob m : w.getEntitiesByClass(Mob.class)) {
                if (!shared(m)) continue;
                Location l = m.getLocation();
                out.add(String.format(java.util.Locale.ROOT, "MOB %s %s %.2f %.2f %.2f %.1f %s", m.getUniqueId(),
                        m.getType().getKey().getKey(), l.getX(), l.getY(), l.getZ(), m.getHealth(), isCopy(m) ? "copy" : "run"));
            }
        }
        out.add("MOBS " + (out.size()));
        return out;
    }

    List<String> status() {
        int copies = 0, run = 0;
        for (World w : Bukkit.getWorlds()) {
            for (Mob m : w.getEntitiesByClass(Mob.class)) {
                if (!shared(m)) continue;
                if (isCopy(m)) copies++; else run++;
            }
        }
        return List.of("Mobs: " + run + " run here, " + copies + " copies; " + handedOver + " handed over, "
                + takenOver + " taken over, " + spawned + " copies made, " + removedByList + " removed");
    }
}
