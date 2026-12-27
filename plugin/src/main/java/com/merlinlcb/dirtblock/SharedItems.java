package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.ItemMove;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Items lying on the ground exist at every home. Each one carries a drop id (the entity id at the
 * home where it appeared). Whoever picks it up first takes it, and it vanishes everywhere else.
 * If two players grab the same item within a fraction of a second, both keep it: rare duplicates
 * are the accepted price of instant play.
 */
final class SharedItems implements Listener {
    private static final int GONE_LIMIT = 100_000;

    private final DirtblockPlugin plugin;
    private final NamespacedKey key;
    private final Map<UUID, Item> byId = new HashMap<>();
    /** Drops taken or destroyed, so a copy saved in an unloaded chunk is removed when it loads. */
    private final Map<UUID, Boolean> gone = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Boolean> eldest) {
            return size() > GONE_LIMIT;
        }
    };

    private Path goneFile;
    /** Drops a player here picked up: when, who, what. If another player took the same one, the later loses it. */
    private record Take(com.merlinlcb.dirtblock.proto.Stamp stamp, UUID player, ItemStack stack) {}
    private final Map<UUID, Take> taken = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Take> eldest) {
            return size() > 10_000;
        }
    };
    /** Who is picking up each drop this tick (the pickup event comes before the removal). */
    private final Map<UUID, UUID> pickingUp = new HashMap<>();

    /** Drops removed as duplicates, so a second clash on the same block does not report them as taken. */
    private final java.util.Set<UUID> discarded = new java.util.HashSet<>();

    private Journal takes;

    private void took(UUID id, Take t) {
        taken.put(id, t);
        if (takes != null) takes.add("t", id.toString(), Journal.fmt(t.stamp()), t.player().toString(), Journal.b64(t.stack().serializeAsBytes()));
    }

    private Take untook(UUID id) {
        Take t = taken.remove(id);
        if (t != null && takes != null) takes.add("x", id.toString());
        return t;
    }

    /** Drops players here picked up, read back after a restart or crash, so a clash settling later still finds who took them. */
    void loadTakes(Path file) {
        takes = new Journal(file, plugin.getLogger());
        for (String[] f : takes.load()) {
            try {
                UUID id = UUID.fromString(f[1]);
                if (f[0].equals("t") && f.length >= 5) {
                    taken.remove(id); // re-added last, in order
                    taken.put(id, new Take(Journal.stamp(f[2]), UUID.fromString(f[3]), ItemStack.deserializeBytes(Journal.unb64(f[4]))));
                } else if (f[0].equals("x")) {
                    taken.remove(id);
                }
            } catch (RuntimeException e) {
                // a line cut short by the crash
            }
        }
        compactTakes();
    }

    private void compactTakes() {
        if (takes == null) return;
        List<String> lines = new ArrayList<>(taken.size());
        for (Map.Entry<UUID, Take> e : taken.entrySet()) {
            Take t = e.getValue();
            lines.add(String.join("\t", "t", e.getKey().toString(), Journal.fmt(t.stamp()), t.player().toString(), Journal.b64(t.stack().serializeAsBytes())));
        }
        takes.rewrite(lines);
    }

    /** Once a second; the file is rewritten when it has grown well past what is kept. */
    void flushTakes() {
        if (takes == null) return;
        if (takes.appended > 20_000) compactTakes();
        else takes.flush();
    }

    /** The taken list survives restarts: a saved copy can sit in an unloaded chunk for days. */
    void loadGone(Path file) {
        goneFile = file;
        if (!Files.exists(file)) return;
        try {
            for (String line : Files.readAllLines(file)) {
                if (!line.isBlank()) gone.put(UUID.fromString(line.trim()), true);
            }
        } catch (IOException | IllegalArgumentException e) {
            plugin.getLogger().warning("Could not read " + file + ": " + e);
        }
    }

    void saveGone() {
        if (goneFile == null) return;
        List<String> lines = new ArrayList<>(gone.size());
        for (UUID id : gone.keySet()) lines.add(id.toString());
        try {
            Path tmp = goneFile.resolveSibling(goneFile.getFileName() + ".tmp");
            Files.createDirectories(goneFile.getParent());
            Files.write(tmp, lines);
            Files.move(tmp, goneFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save " + goneFile + ": " + e);
        }
    }

    SharedItems(DirtblockPlugin plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "drop");
    }

    private UUID idOf(Item it) {
        String s = it.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if (s == null) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---- this home ----------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawn(ItemSpawnEvent e) {
        Item it = e.getEntity();
        if (idOf(it) != null) return; // Spawned by us from another home's drop.
        UUID id = it.getUniqueId();
        it.getPersistentDataContainer().set(key, PersistentDataType.STRING, id.toString());
        byId.put(id, it);
        Location l = it.getLocation();
        Vector v = it.getVelocity();
        ItemMove.Builder m = ItemMove.newBuilder()
                .setItemId(Ids.bytes(id)).setTo("ground")
                .setItem(ByteString.copyFrom(it.getItemStack().serializeAsBytes()))
                .setDimension(Ids.dimension(l.getWorld()))
                .setX(l.getX()).setY(l.getY()).setZ(l.getZ())
                .setVx(v.getX()).setVy(v.getY()).setVz(v.getZ())
                .setPickupDelay(it.getPickupDelay());
        if (it.getThrower() != null) {
            m.setThrower(Ids.bytes(it.getThrower())).setFrom("player:" + it.getThrower());
        }
        send(m);
    }

    /** Drops merged into another here: which, and how many. A player elsewhere who picked one up first keeps it. */
    private record Merged(UUID into, int count) {}
    private final Map<UUID, Merged> merged = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Merged> eldest) {
            return size() > 10_000;
        }
    };

    /**
     * Shared drops merge only one way, the same at every home: into the bigger stack, or with
     * equal stacks into the one with the smaller id (the game tries both ways round, so the other
     * way still happens). The new counts follow the next tick.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMerge(ItemMergeEvent e) {
        UUID src = idOf(e.getEntity()), into = idOf(e.getTarget());
        if (src == null && into == null) return;
        if (src == null || into == null) { e.setCancelled(true); return; }
        int a = e.getEntity().getItemStack().getAmount(), b = e.getTarget().getItemStack().getAmount();
        if (b < a || (b == a && into.compareTo(src) > 0)) e.setCancelled(true);
        if (plugin.debug) plugin.getLogger().info("merge " + src + " (" + a + ") into " + into + " (" + b + "): "
                + (e.isCancelled() ? "not this way" : "yes") + ", " + String.format("%.2f", e.getEntity().getLocation().distance(e.getTarget().getLocation())) + " apart");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMerged(ItemMergeEvent e) {
        Item from = e.getEntity(), to = e.getTarget();
        UUID src = idOf(from), into = idOf(to);
        if (src == null || into == null) return;
        merged.put(src, new Merged(into, from.getItemStack().getAmount()));
        Bukkit.getScheduler().runTask(plugin, () -> {
            // The source's removal (cause MERGE) has gone out already as "gone"; or part of it is left.
            if (from.isValid()) {
                merged.remove(src);
                send(ItemMove.newBuilder().setItemId(Ids.bytes(src)).setFrom("ground").setTo("ground")
                        .setItem(ByteString.copyFrom(from.getItemStack().serializeAsBytes())));
            }
            if (to.isValid()) send(ItemMove.newBuilder().setItemId(Ids.bytes(into)).setFrom("merge:" + src).setTo("ground")
                    .setItem(ByteString.copyFrom(to.getItemStack().serializeAsBytes())));
        });
    }

    /** Part of a stack taken (full inventory or hopper): tell the others what is left. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent e) {
        if (e.getRemaining() > 0) {
            checkLater(e.getItem());
            return;
        }
        UUID id = idOf(e.getItem());
        if (id != null && e.getEntity() instanceof org.bukkit.entity.Player p) {
            pickingUp.put(id, p.getUniqueId());
            took(id, new Take(null, p.getUniqueId(), e.getItem().getItemStack().clone()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHopper(InventoryPickupItemEvent e) {
        checkLater(e.getItem());
    }

    private void checkLater(Item it) {
        UUID id = idOf(it);
        if (id == null) return;
        // A hopper tries every few ticks, mostly taking nothing: send only when the stack changed,
        // or hundreds of drops on one hopper flood every home with updates.
        int before = it.getItemStack().getAmount();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!it.isValid()) return; // Removed: onRemove has sent "gone".
            if (it.getItemStack().getAmount() == before) return;
            send(ItemMove.newBuilder().setItemId(Ids.bytes(id)).setFrom("ground").setTo("ground")
                    .setItem(ByteString.copyFrom(it.getItemStack().serializeAsBytes())));
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRemove(EntityRemoveEvent e) {
        if (!(e.getEntity() instanceof Item it)) return;
        UUID id = idOf(it);
        if (id == null) return;
        byId.remove(id);
        UUID picker = pickingUp.remove(id);
        switch (e.getCause()) {
            case UNLOAD, PLUGIN -> {} // Still lying there; or removed by us on another home's word.
            case PICKUP -> {
                gone.put(id, true);
                if (picker == null) {
                    send(ItemMove.newBuilder().setItemId(Ids.bytes(id)).setFrom("ground").setTo("gone:pickup"));
                    return;
                }
                // Stamped here, to settle it if a player at another home picked up the same drop.
                com.merlinlcb.dirtblock.proto.Stamp stamp = plugin.hlc().now();
                Take t = taken.get(id);
                if (t != null) took(id, new Take(stamp, picker, t.stack()));
                send(ItemMove.newBuilder().setItemId(Ids.bytes(id)).setFrom("ground").setTo("player:" + picker), stamp);
            }
            default -> {
                gone.put(id, true);
                send(ItemMove.newBuilder().setItemId(Ids.bytes(id)).setFrom("ground")
                        .setTo("gone:" + e.getCause().name().toLowerCase()));
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLoad(EntitiesLoadEvent e) {
        for (Entity ent : e.getEntities()) {
            if (!(ent instanceof Item it)) continue;
            UUID id = idOf(it);
            if (id == null) continue;
            if (gone.containsKey(id)) {
                it.remove();
            } else {
                byId.put(id, it);
            }
        }
    }

    /**
     * Remove a drop that turned out to be a duplicate (two homes broke the same block). False if
     * it was already taken, in which case whoever has it keeps it.
     */
    boolean discard(UUID id) {
        if (discarded.contains(id)) return true; // already removed by an earlier clash
        Take t = untook(id);
        if (t != null) {
            // A player here picked up the extra drop: take it back if they still have it.
            discarded.add(id);
            int n = t.stack().getAmount();
            int back = plugin.containers().reclaim("player:" + t.player(), t.stack(), n);
            String name = SharedContainers.name(t.stack());
            plugin.dupes().log("removed", back, name, "drop " + id, "player:" + t.player(), "two homes broke the same block");
            plugin.dupes().log("kept", n - back, name, "drop " + id, "player:" + t.player(), "two homes broke the same block; already used");
            return true;
        }
        if (gone.containsKey(id)) return false;
        gone.put(id, true);
        discarded.add(id);
        Item here = byId.remove(id);
        if (here != null && here.isValid()) here.remove();
        return true;
    }

    private void send(ItemMove.Builder m) {
        send(m, null);
    }

    private void send(ItemMove.Builder m, com.merlinlcb.dirtblock.proto.Stamp stamp) {
        if (plugin.debug) plugin.getLogger().info("item " + Ids.uuid(m.getItemId()) + " -> " + m.getTo());
        Change.Builder c = Change.newBuilder().setItem(m);
        if (stamp != null) c.setStamp(stamp);
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
    }

    // ---- other homes --------------------------------------------------------------------

    void receive(Change c) {
        ItemMove m = c.getItem();
        UUID id = Ids.uuid(m.getItemId());
        if (id == null) return;
        Take mine = taken.get(id);
        if (mine != null && mine.stamp() != null && m.getTo().startsWith("player:")) {
            // A player there picked up the same drop as a player here. The later one gives it back.
            untook(id);
            String name = SharedContainers.name(mine.stack());
            if (Hlc.ORDER.compare(mine.stamp(), c.getStamp()) > 0) {
                int n = mine.stack().getAmount();
                int back = plugin.containers().reclaim("player:" + mine.player(), mine.stack(), n);
                String detail = "also picked up at " + c.getStamp().getHomeId() + " by " + m.getTo() + ", earlier";
                plugin.dupes().log("removed", back, name, "drop " + id, "player:" + mine.player(), detail);
                plugin.dupes().log("kept", n - back, name, "drop " + id, "player:" + mine.player(), detail + "; already used");
            }
            return;
        }
        Merged mergedHere = m.getTo().startsWith("player:") ? merged.remove(id) : null;
        if (mergedHere != null) {
            // A player there picked up a drop that merged into another here: the pickup stands,
            // so the merged stack gives back what it took in.
            Item into = byId.get(mergedHere.into());
            if (into != null && into.isValid()) {
                ItemStack st = into.getItemStack();
                int left = st.getAmount() - mergedHere.count();
                if (left > 0) into.setItemStack(st.asQuantity(left)); else into.remove();
                if (left > 0) send(ItemMove.newBuilder().setItemId(Ids.bytes(mergedHere.into())).setFrom("ground").setTo("ground")
                        .setItem(ByteString.copyFrom(into.getItemStack().serializeAsBytes())));
            }
        }
        Item here = byId.get(id);
        if (here != null && !here.isValid()) here = null;
        if (m.getTo().equals("ground")) {
            if (gone.containsKey(id)) return; // Already taken here.
            if (m.getFrom().startsWith("merge:")) {
                // Another drop merged into this one there. If a player here picked that one up,
                // the pickup stands: this stack stays as it is (the merging home takes it back out).
                UUID src = Ids.parse(m.getFrom().substring(6));
                Take t = src == null ? null : taken.get(src);
                if (t != null && t.stamp() != null) return;
            }
            ItemStack stack = ItemStack.deserializeBytes(m.getItem().toByteArray());
            if (here != null) {
                here.setItemStack(stack);
                return;
            }
            if (m.getDimension().isEmpty()) return; // An update for a drop we never saw.
            World w = Ids.world(m.getDimension());
            if (w == null) return;
            Location loc = new Location(w, m.getX(), m.getY(), m.getZ());
            UUID thrower = Ids.uuid(m.getThrower());
            Item it = w.dropItem(loc, stack, e -> {
                e.getPersistentDataContainer().set(key, PersistentDataType.STRING, id.toString());
                e.setVelocity(new Vector(m.getVx(), m.getVy(), m.getVz()));
                e.setPickupDelay(m.getPickupDelay());
                if (thrower != null) e.setThrower(thrower);
            });
            byId.put(id, it);
        } else if (m.getTo().startsWith("gone") || m.getTo().startsWith("player:")) {
            gone.put(id, true);
            byId.remove(id);
            if (here != null) here.remove();
        }
    }
}
