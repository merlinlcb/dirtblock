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
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boat;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Painting;
import org.bukkit.entity.Player;
import org.bukkit.entity.Wither;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.Sound;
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

    /** A copy of a thing removed here for one of these was taken by a player here. */
    private static final Set<EntityRemoveEvent.Cause> TAKEN = EnumSet.of(EntityRemoveEvent.Cause.DEATH,
            EntityRemoveEvent.Cause.DROP, EntityRemoveEvent.Cause.PICKUP, EntityRemoveEvent.Cause.HIT,
            EntityRemoveEvent.Cause.EXPLODE);
    /** A player at another home rode it this recently, in ticks: that home moves it. */
    private static final int RIDDEN_THERE = 40;

    private final DirtblockPlugin plugin;
    private final Runners runners;
    /** When the last runner of a chunk sent its last list (it let go). */
    private final Map<Runners.Key, Long> lastWord = new HashMap<>();
    /** Entities a player at another home rides, and when we last heard. */
    private final Map<UUID, Long> riddenThere = new HashMap<>();
    private final NamespacedKey copyKey;
    /** A thing's own gravity while it is a copy (copies do not fall). */
    private final NamespacedKey gravityKey;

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
    long spawned, handedOver, takenOver, removedByList, pushes, taken, refreshed;
    /** Removing an entity on another home's word: not a player's doing here. */
    private boolean removing;

    SharedMobs(DirtblockPlugin plugin, Runners runners) {
        this.plugin = plugin;
        this.runners = runners;
        this.copyKey = new NamespacedKey(plugin, "copy");
        this.gravityKey = new NamespacedKey(plugin, "gravity");
    }

    private String me() { return plugin.hlc().homeId(); }

    static boolean shared(Entity e) {
        return e instanceof Mob && !(e instanceof EnderDragon) && !(e instanceof Wither)
                && !e.getScoreboardTags().contains(RemotePlayers.TAG);
    }

    /** Entities without a mind of their own, shared the same way: run by one home, copies elsewhere. */
    static boolean thing(Entity e) {
        return (e instanceof ItemFrame || e instanceof Painting || e instanceof ArmorStand
                || e instanceof Boat || e instanceof Minecart || e instanceof ExperienceOrb)
                && !e.getScoreboardTags().contains(RemotePlayers.TAG);
    }

    /** Everything this class keeps in step: mobs and things. */
    static boolean synced(Entity e) {
        return shared(e) || thing(e);
    }

    /** A player here rides it (or something it carries): this home moves it, whoever runs the chunk. */
    private static boolean riddenHere(Entity e) {
        for (Entity p : e.getPassengers()) if (p instanceof Player || riddenHere(p)) return true;
        return false;
    }

    /** The home that moves this entity: the rider's, or the chunk's runner. */
    private String owner(Entity e) {
        return riddenHere(e) ? me() : runners.runner(Runners.Key.of(e.getLocation()));
    }

    boolean isCopy(Entity e) {
        return e.getPersistentDataContainer().has(copyKey, PersistentDataType.BYTE);
    }

    private void freeze(Entity e) {
        if (isCopy(e)) return;
        markCopy(e);
        if (e instanceof Mob m) m.setTarget(null);
    }

    /** Tag a copy and keep it still: no AI for mobs, no falling or rolling for things. */
    private void markCopy(Entity e) {
        e.getPersistentDataContainer().set(copyKey, PersistentDataType.BYTE, (byte) 1);
        if (e instanceof Mob m) {
            m.setAware(false);
        } else {
            if (!e.getPersistentDataContainer().has(gravityKey, PersistentDataType.BYTE)) {
                e.getPersistentDataContainer().set(gravityKey, PersistentDataType.BYTE, (byte) (e.hasGravity() ? 1 : 0));
            }
            e.setGravity(false);
            e.setVelocity(new org.bukkit.util.Vector());
        }
    }

    private void unfreeze(Entity e) {
        if (!isCopy(e)) return;
        e.getPersistentDataContainer().remove(copyKey);
        if (e instanceof Mob m) {
            m.setAware(true);
        } else {
            Byte g = e.getPersistentDataContainer().get(gravityKey, PersistentDataType.BYTE);
            e.getPersistentDataContainer().remove(gravityKey);
            e.setGravity(g == null || g != 0);
        }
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
                for (Entity en : w.getEntities()) if (synced(en)) freeze(en);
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
            for (Entity m : w.getEntities()) {
                if (!synced(m) || !m.isValid()) continue;
                UUID id = m.getUniqueId();
                Runners.Key k = Runners.Key.of(m.getLocation());
                boolean ridden = riddenHere(m);
                String r = ridden ? me : runners.runner(k);
                if (r.equals(me)) {
                    if (isCopy(m)) {
                        if (!ridden && !settled(k, t)) continue; // wait for the last runner's word
                        Long rt = riddenThere.get(id);
                        if (!ridden && rt != null && t - rt < RIDDEN_THERE) continue; // a player there moves it
                        unfreeze(m); // control moved here: carry on from the copy
                    }
                    MobState s = state(m, t, ridden);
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
                        for (Entity e : c.getEntities()) if (synced(e)) last.addMobIds(Ids.bytes(e.getUniqueId()));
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
            riddenThere.values().removeIf(at -> t - at > RIDDEN_THERE);
            lastWord.values().removeIf(at -> t - at > SETTLE * 4);
        }
    }

    /**
     * Chunks whose last runner is gone for sure, and when: no more of its lists can be on the way,
     * so whoever runs them next carries on at once instead of waiting to settle.
     */
    private final Map<Runners.Key, Long> released = new HashMap<>();

    void released(java.util.Collection<Runners.Key> keys) {
        long t = Bukkit.getCurrentTick();
        for (Runners.Key k : keys) released.put(k, t);
        released.values().removeIf(at -> t - at > SETTLE * 4);
    }

    /** Whether this home may run its mobs in a chunk it runs. */
    private boolean settled(Runners.Key k, long t) {
        if (t - connectedAt < SETTLE * 2) return false;
        Long loaded = loadedAt.get(k);
        if (loaded != null && t - loaded < SETTLE) return false;
        long mine = runners.mineFor(k);
        if (mine >= SETTLE) return true;
        Long gone = released.get(k);
        if (gone != null && t - gone <= SETTLE * 4 && mine >= POSE_EVERY * 2) return true;
        // The last runner already sent its last list since we took it: nothing more to wait for.
        Long word = lastWord.get(k);
        return mine >= POSE_EVERY * 2 && word != null && t - word <= mine;
    }

    /**
     * Mobs loaded from disk may be out of date: another home may have run them since. They start
     * as copies; the home that runs the chunk sends them as they are, or they carry on from here
     * once this home has run the chunk for a moment.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(org.bukkit.event.world.EntitiesLoadEvent e) {
        loadedAt.put(Runners.Key.of(e.getChunk()), (long) Bukkit.getCurrentTick());
        for (Entity en : e.getEntities()) if (synced(en)) freeze(en);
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

    private static MobState.Builder pose(Entity m) {
        Location l = m.getLocation();
        return MobState.newBuilder().setMobId(Ids.bytes(m.getUniqueId()))
                .setX(l.getX()).setY(l.getY()).setZ(l.getZ())
                .setYaw(l.getYaw()).setPitch(l.getPitch())
                .setHeadYaw(m instanceof LivingEntity le ? le.getBodyYaw() : l.getYaw())
                .setHealth(m instanceof LivingEntity le ? (float) le.getHealth() : 0);
    }

    /** What to send about a mob this home runs: null if nothing changed. */
    private MobState state(Entity m, long t, boolean ridden) {
        UUID id = m.getUniqueId();
        MobState.Builder b = pose(m).setTick(t).setRidden(ridden);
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

    private byte[] serialize(Entity m) {
        try {
            return Bukkit.getUnsafe().serializeEntity(m);
        } catch (RuntimeException e) {
            if (plugin.debug) plugin.getLogger().info("Could not save mob " + m.getUniqueId() + ": " + e);
            return null;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRemove(EntityRemoveEvent e) {
        if (!synced(e.getEntity())) return;
        UUID id = e.getEntity().getUniqueId();
        boolean told = dying.remove(id); // its runner said it died: nothing to tell back
        switch (e.getCause()) {
            case UNLOAD, PLUGIN -> { return; } // still there; or removed by us on another home's word
            default -> {}
        }
        if (isCopy(e.getEntity())) {
            // A player here broke or picked up a copy of a thing: the home running it removes its own.
            // A copy of a mob killed here (/kill, or anything the hit route missed): the home running
            // it kills its own, or it would only come back with the next update.
            boolean killed = !thing(e.getEntity()) && !told && e.getCause() == EntityRemoveEvent.Cause.DEATH;
            if ((killed || thing(e.getEntity())) && !removing && TAKEN.contains(e.getCause())) {
                gone.computeIfAbsent(e.getEntity().getWorld(), w -> new ArrayList<>()).add(MobGone.newBuilder()
                        .setMobId(Ids.bytes(id)).setTaken(true).build());
                taken++;
            }
            return;
        }
        if (!runners.runsHere(e.getEntity()) && !riddenHere(e.getEntity())) return;
        lastSent.remove(id);
        lastFull.remove(id);
        gone.computeIfAbsent(e.getEntity().getWorld(), w -> new ArrayList<>()).add(MobGone.newBuilder()
                .setMobId(Ids.bytes(id)).setDied(e.getCause() == EntityRemoveEvent.Cause.DEATH).build());
    }

    /** A player here changed a mob (sheared, named, fed, leashed, traded): send it whole. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEntityEvent e) {
        changed(e.getRightClicked());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteractAt(org.bukkit.event.player.PlayerInteractAtEntityEvent e) {
        changed(e.getRightClicked());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onArmorStand(org.bukkit.event.player.PlayerArmorStandManipulateEvent e) {
        changed(e.getRightClicked());
    }

    /** Hitting an item frame takes its item out; hitting an armor stand may knock it. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onThingHit(org.bukkit.event.entity.EntityDamageByEntityEvent e) {
        if (thing(e.getEntity())) changed(e.getEntity());
    }

    /** A player closed an entity's inventory: a donkey, a chest minecart or boat, a villager's trades. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityInventoryClose(org.bukkit.event.inventory.InventoryCloseEvent e) {
        if (e.getInventory().getHolder(false) instanceof Entity ent) changed(ent);
    }

    /** A copy does not pull items in or pass them on: the home running it does. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyHopperPickup(org.bukkit.event.inventory.InventoryPickupItemEvent e) {
        if (e.getInventory().getHolder(false) instanceof Entity ent && isCopy(ent)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyHopperMove(org.bukkit.event.inventory.InventoryMoveItemEvent e) {
        if ((e.getSource().getHolder(false) instanceof Entity a && isCopy(a))
                || (e.getDestination().getHolder(false) instanceof Entity b && isCopy(b))) e.setCancelled(true);
    }

    /** A copy of a frame or painting falls off only on its runner's word, or when a player here breaks it. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyHangingBreak(org.bukkit.event.hanging.HangingBreakEvent e) {
        if (!isCopy(e.getEntity())) return;
        if (e instanceof org.bukkit.event.hanging.HangingBreakByEntityEvent be && be.getRemover() instanceof Player) return;
        e.setCancelled(true);
    }

    /** Nothing at this home moves a copy vehicle, except a player here getting in. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCopyVehiclePush(org.bukkit.event.vehicle.VehicleEntityCollisionEvent e) {
        if (isCopy(e.getVehicle())) {
            e.setCancelled(true);
            e.setCollisionCancelled(true);
        }
    }

    /** A player here got in: this home moves it from now on, whoever runs the chunk. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMount(org.bukkit.event.entity.EntityMountEvent e) {
        if (!(e.getEntity() instanceof Player)) return;
        Entity v = e.getMount();
        if (!synced(v)) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (v.isValid() && isCopy(v) && riddenHere(v)) unfreeze(v);
        });
    }

    /**
     * A player here changed it. Ours: send it whole at the next round. A copy: send it whole now,
     * for the home running it to take.
     */
    void changed(Entity ent) {
        if (!synced(ent)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!ent.isValid()) return;
            if (!isCopy(ent)) {
                dirty.add(ent.getUniqueId());
                return;
            }
            byte[] data = serialize(ent);
            if (data == null) return;
            send(ent.getWorld(), List.of(pose(ent).setData(ByteString.copyFrom(data)).setPushed(true).setTo("")
                    .setTick(Bukkit.getCurrentTick()).build()), List.of(), List.of());
            pushes++;
            if (plugin.debug) plugin.getLogger().info("pushed " + ent.getUniqueId() + " to " + owner(ent));
        }, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMobPickup(EntityPickupItemEvent e) {
        if (e.getEntity() instanceof Player) return;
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
        if (!e.getEntity().isSilent()) e.setShouldPlayDeathSound(true); // set to 0 health here, not killed by a hit
    }

    // ---- another home runs: follow it -----------------------------------------------------

    void receive(Mobs ms) {
        String from = ms.getRunBy();
        if (from.equals(me())) return;
        if (ms.getStopped()) { // its game server stopped, after its last lists
            released(runners.homeGone(from));
            return;
        }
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
            if (e == null || !synced(e)) continue;
            if (g.getTaken()) {
                if (!thing(e)) {
                    // Their copy of our mob was killed there: ours dies too (its loot drops here
                    // and is shared like any other drop).
                    if (!isCopy(e) && e instanceof LivingEntity le && !le.isDead()) le.setHealth(0);
                    continue;
                }
                // A player there broke or picked up their copy: what it held dropped there.
                removing = true;
                try { e.remove(); } finally { removing = false; }
                continue;
            }
            if (!isCopy(e)) continue;
            if (g.getDied() && e instanceof Mob m) {
                dying.add(m.getUniqueId());
                m.setHealth(0); // the death animation; onDeath drops nothing
            } else {
                removing = true;
                try { e.remove(); } finally { removing = false; }
            }
        }
    }

    private void follow(World w, String from, MobState s) {
        UUID id = Ids.uuid(s.getMobId());
        if (id == null) return;
        Entity m = Bukkit.getEntity(id);
        if (m != null && !synced(m)) return;
        if (m != null && riddenHere(m)) return; // a player here moves it
        Location loc = new Location(w, s.getX(), s.getY(), s.getZ(), s.getYaw(), s.getPitch());
        if (!w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)
                || !w.getChunkAt(loc.getBlockX() >> 4, loc.getBlockZ() >> 4).isEntitiesLoaded()) {
            if (m != null && isCopy(m)) m.remove(); // nobody here sees that spot
            return;
        }
        Runners.Key k = Runners.Key.of(loc);
        if (s.getRidden()) riddenThere.put(id, (long) Bukkit.getCurrentTick()); else riddenThere.remove(id);
        if (s.getTo().equals(me())) {
            // Handed to this home: the whole mob, as it was there.
            m = replace(m, s, w, loc);
            if (m != null && runners.runsHere(loc)) unfreeze(m);
            return;
        }
        if (s.getPushed() && s.getTo().isEmpty() && m != null && !isCopy(m)) {
            // A player there changed our mob: take their version and keep running it.
            if (plugin.debug) plugin.getLogger().info("took " + id + " as changed at " + from);
            replace(m, s, w, loc);
            return;
        }
        if (m != null && !isCopy(m)) {
            if (!s.getRidden() && runners.runsHere(loc) && runners.heardFrom(k, from)) return; // ours: they will yield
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
        } else if (!s.getData().isEmpty()) {
            refresh(m, s);
        }
        Location at = m.getLocation();
        if (at.getWorld() != w || at.distanceSquared(loc) > 1e-4
                || Math.abs(at.getYaw() - loc.getYaw()) > 1 || Math.abs(at.getPitch() - loc.getPitch()) > 1) {
            m.teleport(loc, TeleportFlag.EntityState.RETAIN_PASSENGERS, TeleportFlag.EntityState.RETAIN_VEHICLE);
        }
        if (!(m instanceof LivingEntity le)) return;
        le.setBodyYaw(s.getHeadYaw());
        double max = le.getAttribute(Attribute.MAX_HEALTH) == null ? 20 : le.getAttribute(Attribute.MAX_HEALTH).getValue();
        double h = Math.min(s.getHealth(), max);
        if (h > 0 && Math.abs(le.getHealth() - h) > 0.01) {
            if (h < le.getHealth()) {
                le.playHurtAnimation(0);
                Sound hurt = le.getHurtSound();
                if (hurt != null && !le.isSilent()) le.getWorld().playSound(le, hurt, 1, 1);
            }
            le.setHealth(h);
        }
    }

    /** Remove copies the runner no longer has in that chunk. */
    private void list(World w, String from, ChunkMobs cl) {
        Runners.Key k = new Runners.Key(w, cl.getX(), cl.getZ());
        if (cl.getLast()) lastWord.put(k, (long) Bukkit.getCurrentTick());
        if (!cl.getLast() && runners.heardFrom(k, from)) return; // we run it; they yield
        if (!w.isChunkLoaded(cl.getX(), cl.getZ())) return;
        Chunk c = w.getChunkAt(cl.getX(), cl.getZ());
        if (!c.isEntitiesLoaded()) return;
        Set<UUID> ids = new HashSet<>();
        for (ByteString b : cl.getMobIdsList()) ids.add(Ids.uuid(b));
        long t = Bukkit.getCurrentTick();
        for (Entity e : c.getEntities()) {
            if (!synced(e) || !isCopy(e) || ids.contains(e.getUniqueId()) || riddenHere(e)) continue;
            Long at = handed.get(e.getUniqueId());
            if (at != null && t - at < GRACE) continue;
            removing = true;
            try { e.remove(); } finally { removing = false; }
            removedByList++;
        }
    }

    /**
     * The runner's now-and-then whole copy: bring over what players see and use without making
     * the copy again: what it holds, what it wears, what it sells.
     */
    private void refresh(Entity m, MobState s) {
        Entity was;
        try {
            was = Bukkit.getUnsafe().deserializeEntity(s.getData().toByteArray(), m.getWorld(), false, false);
        } catch (RuntimeException ex) {
            return;
        }
        if (was == null || was.getType() != m.getType()) return;
        if (was instanceof org.bukkit.inventory.InventoryHolder a && m instanceof org.bukkit.inventory.InventoryHolder b
                && a.getInventory().getSize() == b.getInventory().getSize()
                && !java.util.Arrays.equals(a.getInventory().getContents(), b.getInventory().getContents())
                && b.getInventory().getViewers().isEmpty()) {
            b.getInventory().setContents(a.getInventory().getContents());
            refreshed++;
        }
        if (was instanceof ItemFrame a && m instanceof ItemFrame b) {
            if (!a.getItem().equals(b.getItem())) {
                if (plugin.debug) plugin.getLogger().info("refreshed " + m.getUniqueId() + " item " + a.getItem().getType());
                b.setItem(a.getItem(), false);
                refreshed++;
            }
            if (a.getRotation() != b.getRotation()) b.setRotation(a.getRotation());
        }
        if (was instanceof LivingEntity a && m instanceof LivingEntity b && a.getEquipment() != null && b.getEquipment() != null) {
            for (org.bukkit.inventory.EquipmentSlot slot : org.bukkit.inventory.EquipmentSlot.values()) {
                if (!a.canUseEquipmentSlot(slot) || !b.canUseEquipmentSlot(slot)) continue;
                org.bukkit.inventory.ItemStack x = a.getEquipment().getItem(slot), y = b.getEquipment().getItem(slot);
                if (!x.equals(y)) { b.getEquipment().setItem(slot, x, true); refreshed++; }
            }
        }
        if (was instanceof org.bukkit.inventory.Merchant a && m instanceof org.bukkit.inventory.Merchant b
                && !b.isTrading() && !a.getRecipes().equals(b.getRecipes())) {
            b.setRecipes(a.getRecipes());
            refreshed++;
        }
        if (refreshLooks(was, m)) refreshed++;
    }

    /** Name tag, age, saddle, wool, collar, owner, sitting, job: true if anything changed. */
    static boolean refreshLooks(Entity a, Entity b) {
        boolean changed = false;
        if (!java.util.Objects.equals(a.customName(), b.customName())) { b.customName(a.customName()); changed = true; }
        if (a.isCustomNameVisible() != b.isCustomNameVisible()) { b.setCustomNameVisible(a.isCustomNameVisible()); changed = true; }
        if (a.isGlowing() != b.isGlowing()) { b.setGlowing(a.isGlowing()); changed = true; }
        if (a instanceof org.bukkit.entity.Ageable x && b instanceof org.bukkit.entity.Ageable y && x.isAdult() != y.isAdult()) {
            y.setAge(x.getAge()); changed = true;
        }
        if (a instanceof org.bukkit.entity.Steerable x && b instanceof org.bukkit.entity.Steerable y && x.hasSaddle() != y.hasSaddle()) {
            y.setSaddle(x.hasSaddle()); changed = true;
        }
        if (a instanceof org.bukkit.entity.Sheep x && b instanceof org.bukkit.entity.Sheep y && x.isSheared() != y.isSheared()) {
            y.setSheared(x.isSheared()); changed = true;
        }
        if (a instanceof org.bukkit.material.Colorable x && b instanceof org.bukkit.material.Colorable y && x.getColor() != y.getColor()) {
            y.setColor(x.getColor()); changed = true;
        }
        if (a instanceof org.bukkit.entity.Tameable x && b instanceof org.bukkit.entity.Tameable y
                && (x.isTamed() != y.isTamed() || !java.util.Objects.equals(x.getOwnerUniqueId(), y.getOwnerUniqueId()))) {
            y.setTamed(x.isTamed());
            y.setOwner(x.getOwnerUniqueId() == null ? null : Bukkit.getOfflinePlayer(x.getOwnerUniqueId()));
            changed = true;
        }
        if (a instanceof org.bukkit.entity.Sittable x && b instanceof org.bukkit.entity.Sittable y && x.isSitting() != y.isSitting()) {
            y.setSitting(x.isSitting()); changed = true;
        }
        if (a instanceof org.bukkit.entity.Wolf x && b instanceof org.bukkit.entity.Wolf y && x.getCollarColor() != y.getCollarColor()) {
            y.setCollarColor(x.getCollarColor()); changed = true;
        }
        if (a instanceof org.bukkit.entity.Villager x && b instanceof org.bukkit.entity.Villager y
                && (x.getProfession() != y.getProfession() || x.getVillagerLevel() != y.getVillagerLevel())) {
            y.setProfession(x.getProfession());
            y.setVillagerLevel(x.getVillagerLevel());
            changed = true;
        }
        return changed;
    }

    private Entity replace(Entity m, MobState s, World w, Location loc) {
        if (s.getData().isEmpty()) return m;
        if (m != null) {
            removing = true;
            try { m.remove(); } finally { removing = false; }
        }
        Entity made = spawnCopy(s, w, loc);
        if (made == null && m != null) plugin.getLogger().warning("Lost mob " + s + " while replacing it");
        return made;
    }

    private Entity spawnCopy(MobState s, World w, Location loc) {
        Entity e;
        try {
            e = Bukkit.getUnsafe().deserializeEntity(s.getData().toByteArray(), w, true, false);
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Could not make mob " + Ids.uuid(s.getMobId()) + ": " + ex);
            return null;
        }
        if (e == null || !synced(e)) return null;
        markCopy(e);
        spawning = true;
        try {
            if (!e.spawnAt(loc, SpawnReason.CUSTOM)) return null;
        } finally {
            spawning = false;
        }
        return e;
    }

    /** Test helper: every shared mob here, one line each. */
    List<String> list() {
        List<String> out = new java.util.ArrayList<>();
        for (World w : Bukkit.getWorlds()) {
            for (Entity m : w.getEntities()) {
                if (!synced(m)) continue;
                Location l = m.getLocation();
                out.add(String.format(java.util.Locale.ROOT, "MOB %s %s %.2f %.2f %.2f %.1f %s", m.getUniqueId(),
                        m.getType().getKey().getKey(), l.getX(), l.getY(), l.getZ(),
                        m instanceof LivingEntity le ? le.getHealth() : 0.0, isCopy(m) ? "copy" : "run"));
            }
        }
        out.add("MOBS " + (out.size()));
        return out;
    }

    List<String> status() {
        int copies = 0, run = 0, things = 0;
        for (World w : Bukkit.getWorlds()) {
            for (Entity m : w.getEntities()) {
                if (!synced(m)) continue;
                if (thing(m)) things++;
                if (isCopy(m)) copies++; else run++;
            }
        }
        return List.of("Mobs: " + run + " run here, " + copies + " copies (" + things + " things); " + handedOver
                + " handed over, " + takenOver + " taken over, " + spawned + " copies made, " + removedByList
                + " removed, " + pushes + " pushed, " + taken + " taken, " + refreshed + " refreshed");
    }
}
