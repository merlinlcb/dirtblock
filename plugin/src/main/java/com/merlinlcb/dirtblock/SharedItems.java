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
    /** Drops removed as duplicates, so a second clash on the same block does not report them as taken. */
    private final java.util.Set<UUID> discarded = new java.util.HashSet<>();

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

    /** Merging differs from home to home, so shared items don't merge. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMerge(ItemMergeEvent e) {
        if (idOf(e.getEntity()) != null || idOf(e.getTarget()) != null) e.setCancelled(true);
    }

    /** Part of a stack taken (full inventory or hopper): tell the others what is left. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent e) {
        if (e.getRemaining() > 0) checkLater(e.getItem());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHopper(InventoryPickupItemEvent e) {
        checkLater(e.getItem());
    }

    private void checkLater(Item it) {
        UUID id = idOf(it);
        if (id == null) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!it.isValid()) return; // Removed: onRemove has sent "gone".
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
        switch (e.getCause()) {
            case UNLOAD, PLUGIN -> {} // Still lying there; or removed by us on another home's word.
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
        if (gone.containsKey(id)) return false;
        gone.put(id, true);
        discarded.add(id);
        Item here = byId.remove(id);
        if (here != null && here.isValid()) here.remove();
        return true;
    }

    private void send(ItemMove.Builder m) {
        if (plugin.debug) plugin.getLogger().info("item " + Ids.uuid(m.getItemId()) + " -> " + m.getTo());
        plugin.link().send(Envelope.newBuilder().setChange(Change.newBuilder().setItem(m)).build(), false);
    }

    // ---- other homes --------------------------------------------------------------------

    void receive(ItemMove m) {
        UUID id = Ids.uuid(m.getItemId());
        if (id == null) return;
        Item here = byId.get(id);
        if (here != null && !here.isValid()) here = null;
        if (m.getTo().equals("ground")) {
            if (gone.containsKey(id)) return; // Already taken here.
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
