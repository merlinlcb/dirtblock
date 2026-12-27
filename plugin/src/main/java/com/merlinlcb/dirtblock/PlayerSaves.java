package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.PlayerSave;
import com.merlinlcb.dirtblock.proto.Stamp;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Every home keeps the latest copy of each player's inventory, health and position, so anyone can
 * join a different home when theirs is down. The home a player is at sends a save when any of
 * that changes (position alone: once a minute), when they leave, and right after they move items
 * in or out of a container.
 * <p>
 * The newest save of each player is kept in {@code players/<uuid>.bin}, including the ones made
 * here, outside the world files. The player's own data carries the stamp of the save it matches,
 * so after a crash rolls the world back, or after playing at another home, joining here loads
 * the newer save.
 */
final class PlayerSaves implements Listener {
    private static final long POSITION_EVERY_MS = 60_000;
    /** A save that arrives this soon after the player joined here still applies (they just switched homes). */
    private static final long JUST_JOINED_MS = 15_000;

    private final DirtblockPlugin plugin;
    private final Path dir;
    private final NamespacedKey key;
    private final Map<UUID, PlayerSave> lastSent = new HashMap<>();
    private final Map<UUID, Long> lastSentAt = new HashMap<>();
    private final Map<UUID, Long> joinedAt = new HashMap<>();
    long sent, received, loaded;

    PlayerSaves(DirtblockPlugin plugin, Path dir) {
        this.plugin = plugin;
        this.dir = dir;
        this.key = new NamespacedKey(plugin, "save-stamp");
    }

    private static String fmt(Stamp s) {
        return s.getTimeMs() + ":" + s.getCounter() + ":" + s.getHomeId();
    }

    private static Stamp parse(String s) {
        if (s == null) return null;
        String[] f = s.split(":", 3);
        if (f.length != 3) return null;
        try {
            return Stamp.newBuilder().setTimeMs(Long.parseLong(f[0])).setCounter(Integer.parseInt(f[1])).setHomeId(f[2]).build();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private PlayerSave build(Player p) {
        Location l = p.getLocation();
        return PlayerSave.newBuilder()
                .setInventory(ByteString.copyFrom(ItemStack.serializeItemsAsBytes(p.getInventory().getContents())))
                .setEnderChest(ByteString.copyFrom(ItemStack.serializeItemsAsBytes(p.getEnderChest().getContents())))
                .setHealth(p.getHealth()).setFood(p.getFoodLevel()).setSaturation(p.getSaturation())
                .setLevel(p.getLevel()).setExp(p.getExp())
                .setDimension(Ids.dimension(l.getWorld())).setX(l.getX()).setY(l.getY()).setZ(l.getZ())
                .setYaw(l.getYaw()).setPitch(l.getPitch())
                .setHeldSlot(p.getInventory().getHeldItemSlot()).setGameMode(p.getGameMode().name())
                .setFireTicks(p.getFireTicks()).setAir(p.getRemainingAir())
                .build();
    }

    private static PlayerSave withoutPosition(PlayerSave s) {
        return s.toBuilder().clearX().clearY().clearZ().clearYaw().clearPitch().clearFireTicks().clearAir().build();
    }

    /** Send this player's save if it changed. */
    void send(Player p) {
        send(p, false);
    }

    private void send(Player p, boolean leaving) {
        UUID id = p.getUniqueId();
        PlayerSave s = build(p);
        PlayerSave prev = lastSent.get(id);
        long now = System.currentTimeMillis();
        if (prev != null && withoutPosition(prev).equals(withoutPosition(s))) {
            boolean moved = !prev.equals(s);
            if (!moved) return;
            if (!leaving && now - lastSentAt.getOrDefault(id, 0L) < POSITION_EVERY_MS) return;
        }
        Stamp stamp = plugin.hlc().now();
        Change c = Change.newBuilder().setStamp(stamp).setPlayerId(Ids.bytes(id)).setPlayer(s).build();
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
        store(id, c);
        p.getPersistentDataContainer().set(key, PersistentDataType.STRING, fmt(stamp));
        lastSent.put(id, s);
        lastSentAt.put(id, now);
        sent++;
    }

    /**
     * Take up to n of this kind out of an offline player's newest save, as a new save that every home
     * gets, so they find it gone wherever they next join. Returns how many were found.
     */
    int takeFromSave(UUID id, ItemStack kind, int n) {
        Change cur = load(id);
        if (cur == null || cur.getPlayer().getInventory().isEmpty()) return 0;
        ItemStack[] inv;
        try {
            inv = ItemStack.deserializeItemsFromBytes(cur.getPlayer().getInventory().toByteArray());
        } catch (RuntimeException e) {
            return 0;
        }
        int got = 0;
        for (int i = 0; i < inv.length && got < n; i++) {
            ItemStack s = inv[i];
            if (s == null || s.isEmpty() || !s.isSimilar(kind)) continue;
            int k = Math.min(n - got, s.getAmount());
            inv[i] = s.getAmount() == k ? null : s.asQuantity(s.getAmount() - k);
            got += k;
        }
        if (got == 0) return 0;
        PlayerSave s = cur.getPlayer().toBuilder().setInventory(ByteString.copyFrom(ItemStack.serializeItemsAsBytes(inv))).build();
        Change c = Change.newBuilder().setStamp(plugin.hlc().now()).setPlayerId(Ids.bytes(id)).setPlayer(s).build();
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
        store(id, c);
        sent++;
        return got;
    }

    /** Test helper: put items in an offline player's save (making one if they have none). */
    void giveToSave(UUID id, ItemStack stack) {
        Change cur = load(id);
        PlayerSave.Builder s = cur == null ? PlayerSave.newBuilder().setHealth(20).setFood(20) : cur.getPlayer().toBuilder();
        ItemStack[] inv = s.getInventory().isEmpty() ? new ItemStack[41] : ItemStack.deserializeItemsFromBytes(s.getInventory().toByteArray());
        for (int i = 0; i < inv.length; i++) {
            if (inv[i] == null || inv[i].isEmpty()) {
                inv[i] = stack;
                break;
            }
        }
        s.setInventory(ByteString.copyFrom(ItemStack.serializeItemsAsBytes(inv)));
        Change c = Change.newBuilder().setStamp(plugin.hlc().now()).setPlayerId(Ids.bytes(id)).setPlayer(s).build();
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
        store(id, c);
    }

    /** Test helper: how many of this item a player's newest save holds. */
    int countInSave(UUID id, org.bukkit.Material m) {
        Change cur = load(id);
        if (cur == null || cur.getPlayer().getInventory().isEmpty()) return 0;
        int n = 0;
        for (ItemStack s : ItemStack.deserializeItemsFromBytes(cur.getPlayer().getInventory().toByteArray()))
            if (s != null && s.getType() == m) n += s.getAmount();
        return n;
    }

    /** Every few seconds. */
    void tick() {
        for (Player p : Bukkit.getOnlinePlayers()) send(p);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        send(e.getPlayer(), true);
        UUID id = e.getPlayer().getUniqueId();
        lastSent.remove(id);
        lastSentAt.remove(id);
        joinedAt.remove(id);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        joinedAt.put(p.getUniqueId(), System.currentTimeMillis());
        Change latest = load(p.getUniqueId());
        if (latest == null) return;
        Stamp have = parse(p.getPersistentDataContainer().get(key, PersistentDataType.STRING));
        if (have == null || Hlc.ORDER.compare(latest.getStamp(), have) > 0) apply(p, latest);
        else lastSent.put(p.getUniqueId(), build(p));
    }

    /** A save from another home. */
    void receive(Change c) {
        UUID id = Ids.uuid(c.getPlayerId());
        if (id == null) return;
        received++;
        Change cur = load(id);
        if (cur != null && Hlc.ORDER.compare(c.getStamp(), cur.getStamp()) <= 0) return;
        store(id, c);
        Player p = Bukkit.getPlayer(id);
        if (p != null && System.currentTimeMillis() - joinedAt.getOrDefault(id, 0L) < JUST_JOINED_MS) apply(p, c);
    }

    private void apply(Player p, Change c) {
        PlayerSave s = c.getPlayer();
        try {
            if (!s.getInventory().isEmpty()) p.getInventory().setContents(ItemStack.deserializeItemsFromBytes(s.getInventory().toByteArray()));
            if (!s.getEnderChest().isEmpty()) p.getEnderChest().setContents(ItemStack.deserializeItemsFromBytes(s.getEnderChest().toByteArray()));
        } catch (RuntimeException e) {
            plugin.getLogger().warning("Could not load the inventory of " + p.getName() + " from " + c.getStamp().getHomeId() + ": " + e);
            return;
        }
        var maxHealth = p.getAttribute(Attribute.MAX_HEALTH);
        double max = maxHealth == null ? 20 : maxHealth.getValue();
        if (s.getHealth() > 0) p.setHealth(Math.min(max, s.getHealth()));
        p.setFoodLevel(s.getFood());
        p.setSaturation(s.getSaturation());
        p.setLevel(s.getLevel());
        p.setExp(Math.max(0, Math.min(1, s.getExp())));
        p.getInventory().setHeldItemSlot(Math.max(0, Math.min(8, s.getHeldSlot())));
        p.setFireTicks(s.getFireTicks());
        p.setRemainingAir(s.getAir());
        try {
            if (!s.getGameMode().isEmpty()) p.setGameMode(GameMode.valueOf(s.getGameMode()));
        } catch (IllegalArgumentException ignored) {
            // A game mode this version does not know: keep the current one.
        }
        World w = Ids.world(s.getDimension());
        if (w != null) p.teleport(new Location(w, s.getX(), s.getY(), s.getZ(), s.getYaw(), s.getPitch()));
        p.getPersistentDataContainer().set(key, PersistentDataType.STRING, fmt(c.getStamp()));
        lastSent.put(p.getUniqueId(), s);
        lastSentAt.put(p.getUniqueId(), System.currentTimeMillis());
        loaded++;
        plugin.getLogger().info("Loaded " + p.getName() + "'s inventory and position from their save at "
                + (c.getStamp().getHomeId().equals(plugin.hlc().homeId()) ? "this home" : c.getStamp().getHomeId()));
    }

    private Path file(UUID id) {
        return dir.resolve(id + ".bin");
    }

    private Change load(UUID id) {
        Path f = file(id);
        if (!Files.exists(f)) return null;
        try {
            return Change.parseFrom(Files.readAllBytes(f));
        } catch (IOException e) {
            plugin.getLogger().warning("Could not read " + f + ": " + e);
            return null;
        }
    }

    private void store(UUID id, Change c) {
        try {
            Files.createDirectories(dir);
            Path f = file(id), tmp = dir.resolve(id + ".tmp");
            Files.write(tmp, c.toByteArray());
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save the save of " + id + ": " + e);
        }
    }

    java.util.List<String> status() {
        return java.util.List.of("Player saves: " + sent + " sent, " + received + " received, " + loaded + " loaded on join");
    }
}
