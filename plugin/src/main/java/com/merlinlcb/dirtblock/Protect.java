package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Area;
import com.merlinlcb.dirtblock.proto.Areas;
import com.merlinlcb.dirtblock.proto.PlayerHome;
import com.merlinlcb.dirtblock.proto.PlayerHomes;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.InventoryHolder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Protected home areas, from the game side. The sync service decides which areas are sealed (their
 * home is out of reach) and when the wall goes up; this class enforces it:
 * <ul>
 * <li>Sealed: nothing inside changes. Players from other homes cannot build, break, open or hit
 * anything there; water, lava, fire, growth, pistons, hoppers, redstone and explosions stop at the
 * edge; mobs inside stand still. Players registered to the area's home are let through as usual.</li>
 * <li>Walled (30 seconds later): other players cannot walk, fly, pearl or portal in, anyone inside is
 * moved to the nearest safe spot outside, and red particles show the edge.</li>
 * </ul>
 * The owner's own server never seals its area. Minecraft's world border only keeps players in, so
 * the wall is particles plus movement checks.
 */
final class Protect implements Listener {
    private static final String FROZEN_TAG = "dirtblock-sealed";
    private static final int SHOW_WALL_WITHIN = 24;

    record Box(String home, String dimension, int x1, int z1, int x2, int z2, boolean sealed, boolean walled) {
        boolean has(String dim, int x, int z) {
            return dimension.equals(dim) && x >= x1 && x <= x2 && z >= z1 && z <= z2;
        }
    }

    private final DirtblockPlugin plugin;
    private volatile List<Box> boxes = List.of();
    private volatile Map<UUID, String> homes = Map.of();
    private volatile String selfHome = "";

    Protect(DirtblockPlugin plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20, 20);
        Bukkit.getScheduler().runTaskTimer(plugin, this::drawWalls, 25, 10);
    }

    // ---- from the sync service (any thread) ----

    void receive(Areas a) {
        Map<String, Box> before = new HashMap<>();
        for (Box b : boxes) before.put(b.home(), b);
        boxes = a.getAreasList().stream().map(x -> new Box(x.getHomeId(), x.getDimension(), x.getX1(), x.getZ1(),
                x.getX2(), x.getZ2(), x.getSealed(), x.getWalled())).toList();
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (Box b : boxes) {
                Box old = before.get(b.home());
                if (b.walled() && (old == null || !old.walled())) {
                    plugin.getLogger().info("Protected area of " + b.home() + " is walled");
                    tell(b, "The wall around " + b.home() + "'s area is up until that home is back.");
                } else if (b.sealed() && (old == null || !old.sealed())) {
                    plugin.getLogger().info("Protected area of " + b.home() + " is sealed");
                } else if (!b.sealed() && old != null && old.sealed()) {
                    plugin.getLogger().info("Protected area of " + b.home() + " is open");
                    tell(b, b.home() + " is back: its area is open again.");
                }
            }
            tick();
        });
    }

    void receive(PlayerHomes h) {
        Map<UUID, String> m = new HashMap<>();
        for (PlayerHome r : h.getHomesList()) m.put(Ids.uuid(r.getPlayerUuid()), r.getHomeId());
        homes = m;
        selfHome = h.getSelfHome();
    }

    private void tell(Box b, String msg) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (near(b, p.getLocation(), 64)) p.sendActionBar(Component.text(msg, NamedTextColor.GOLD));
        }
    }

    // ---- questions ----

    String homeOf(UUID player) {
        return homes.get(player);
    }

    String selfHome() {
        return selfHome;
    }

    List<Box> boxes() {
        return boxes;
    }

    private Box sealedAt(World w, int x, int z) {
        String dim = Ids.dimension(w);
        for (Box b : boxes) if (b.sealed() && b.has(dim, x, z)) return b;
        return null;
    }

    private Box sealedAt(Location l) {
        return l == null || l.getWorld() == null ? null : sealedAt(l.getWorld(), l.getBlockX(), l.getBlockZ());
    }

    private Box sealedAt(Block b) {
        return sealedAt(b.getWorld(), b.getX(), b.getZ());
    }

    /** May this player (null: no player, e.g. water or a piston) change things here? */
    boolean canChange(UUID player, Location l) {
        Box b = sealedAt(l);
        return b == null || (player != null && b.home().equals(homes.get(player)));
    }

    private boolean canChange(UUID player, Block blk) {
        Box b = sealedAt(blk);
        return b == null || (player != null && b.home().equals(homes.get(player)));
    }

    private Box walledAt(Location l, UUID player) {
        Box b = sealedAt(l);
        if (b == null || !b.walled() || (player != null && b.home().equals(homes.get(player)))) return null;
        return b;
    }

    private static UUID who(Entity e) {
        if (e instanceof Player p) return p.getUniqueId();
        if (e instanceof Projectile pr && pr.getShooter() instanceof Player p) return p.getUniqueId();
        return null;
    }

    private void deny(Cancellable e, Player p) {
        e.setCancelled(true);
        if (p != null) p.sendActionBar(Component.text("This home's area is sealed until it is back online.", NamedTextColor.RED));
    }

    // ---- players changing things ----

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getBlock())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getBlock())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onInteract(PlayerInteractEvent e) {
        Block b = e.getClickedBlock();
        if (b != null && !canChange(e.getPlayer().getUniqueId(), b)) {
            e.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
            e.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
            deny(e, e.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getRightClicked().getLocation())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onArmorStand(PlayerArmorStandManipulateEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getRightClicked().getLocation())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBucket(PlayerBucketEmptyEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getBlock())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBucket(PlayerBucketFillEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getBlock())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHangingPlace(HangingPlaceEvent e) {
        if (!canChange(e.getPlayer() == null ? null : e.getPlayer().getUniqueId(), e.getEntity().getLocation())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHangingBreak(HangingBreakEvent e) {
        UUID p = e instanceof HangingBreakByEntityEvent be ? who(be.getRemover()) : null;
        if (!canChange(p, e.getEntity().getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        // Mobs and items inside a sealed area are frozen: nothing hurts them. Players are left alone,
        // except that players from other homes cannot hurt one another inside.
        if (sealedAt(e.getEntity().getLocation()) == null) return;
        if (e.getEntity() instanceof Player victim) {
            if (e instanceof EntityDamageByEntityEvent be && who(be.getDamager()) != null
                    && !canChange(who(be.getDamager()), victim.getLocation())) e.setCancelled(true);
            return;
        }
        UUID p = e instanceof EntityDamageByEntityEvent be ? who(be.getDamager()) : null;
        if (!canChange(p, e.getEntity().getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent e) {
        if (!canChange(who(e.getEntity()), e.getItem().getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getPlayer().getLocation())) deny(e, e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onSign(SignChangeEvent e) {
        if (!canChange(e.getPlayer().getUniqueId(), e.getBlock())) deny(e, e.getPlayer());
    }

    // ---- the world changing by itself ----

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        if (sealedAt(e.getBlock()) != null || sealedAt(e.getToBlock()) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPiston(BlockPistonExtendEvent e) {
        if (sealedAt(e.getBlock()) != null) { e.setCancelled(true); return; }
        for (Block b : e.getBlocks()) {
            if (sealedAt(b) != null || sealedAt(b.getRelative(e.getDirection())) != null) { e.setCancelled(true); return; }
        }
        if (sealedAt(e.getBlock().getRelative(e.getDirection())) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPiston(BlockPistonRetractEvent e) {
        if (sealedAt(e.getBlock()) != null) { e.setCancelled(true); return; }
        for (Block b : e.getBlocks()) {
            if (sealedAt(b) != null || sealedAt(b.getRelative(e.getDirection())) != null) { e.setCancelled(true); return; }
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        if (sealedAt(e.getLocation()) != null) { e.setCancelled(true); return; }
        e.blockList().removeIf(b -> sealedAt(b) != null);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onExplode(BlockExplodeEvent e) {
        if (sealedAt(e.getBlock()) != null) { e.setCancelled(true); return; }
        e.blockList().removeIf(b -> sealedAt(b) != null);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent e) {
        if (inSealed(e.getSource().getHolder()) || inSealed(e.getDestination().getHolder())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHopperPickup(org.bukkit.event.inventory.InventoryPickupItemEvent e) {
        if (sealedAt(e.getItem().getLocation()) != null || inSealed(e.getInventory().getHolder())) e.setCancelled(true);
    }

    private boolean inSealed(InventoryHolder h) {
        if (h instanceof org.bukkit.block.BlockState s) return sealedAt(s.getBlock()) != null;
        if (h instanceof org.bukkit.block.DoubleChest d) return sealedAt(d.getLocation()) != null;
        if (h instanceof Entity en) return sealedAt(en.getLocation()) != null;
        return false;
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void a(BlockSpreadEvent e) { if (sealedAt(e.getBlock()) != null || sealedAt(e.getSource()) != null) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void b(BlockGrowEvent e) { if (sealedAt(e.getBlock()) != null) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void c(BlockFormEvent e) { if (sealedAt(e.getBlock()) != null) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void d(BlockFadeEvent e) { if (sealedAt(e.getBlock()) != null) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void f(BlockBurnEvent e) { if (sealedAt(e.getBlock()) != null) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void g(BlockIgniteEvent e) {
        UUID p = e.getPlayer() == null ? null : e.getPlayer().getUniqueId();
        if (!canChange(p, e.getBlock())) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void h(LeavesDecayEvent e) { if (sealedAt(e.getBlock()) != null) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void i(EntityChangeBlockEvent e) { if (!canChange(who(e.getEntity()), e.getBlock())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void j(CreatureSpawnEvent e) {
        if (e.getSpawnReason() != CreatureSpawnEvent.SpawnReason.CUSTOM && sealedAt(e.getLocation()) != null) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void k(BlockDispenseEvent e) { if (sealedAt(e.getBlock()) != null) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void l(StructureGrowEvent e) {
        if (sealedAt(e.getLocation()) != null) { e.setCancelled(true); return; }
        e.getBlocks().removeIf(s -> sealedAt(s.getBlock()) != null);
    }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void m(BlockFertilizeEvent e) {
        UUID p = e.getPlayer() == null ? null : e.getPlayer().getUniqueId();
        if (!canChange(p, e.getBlock())) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.LOW) public void n(BlockRedstoneEvent e) { if (sealedAt(e.getBlock()) != null) e.setNewCurrent(e.getOldCurrent()); }
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true) public void o(EntityInteractEvent e) { if (!canChange(who(e.getEntity()), e.getBlock())) e.setCancelled(true); }

    // ---- the wall ----

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        if (!e.hasChangedBlock()) return;
        Player p = e.getPlayer();
        if (walledAlong(e.getFrom(), e.getTo(), p.getUniqueId())) {
            e.setTo(e.getFrom().setDirection(e.getTo().getDirection()));
            p.setVelocity(new org.bukkit.util.Vector()); // an elytra flight or a knockback does not carry on
            p.sendActionBar(Component.text("Walled off until that home is back online.", NamedTextColor.RED));
        }
    }

    /** A rider does not get PlayerMoveEvent: stop the vehicle at the wall and put the rider down outside. */
    @EventHandler(priority = EventPriority.LOW)
    public void onVehicleMove(org.bukkit.event.vehicle.VehicleMoveEvent e) {
        Location from = e.getFrom(), to = e.getTo();
        if (from.getBlockX() == to.getBlockX() && from.getBlockZ() == to.getBlockZ()) return;
        org.bukkit.entity.Vehicle v = e.getVehicle();
        for (org.bukkit.entity.Entity rider : List.copyOf(v.getPassengers())) {
            if (!(rider instanceof Player p) || !walledAlong(from, to, p.getUniqueId())) continue;
            v.removePassenger(p); // first: a vehicle with riders cannot be teleported
            v.setVelocity(new org.bukkit.util.Vector());
            v.teleport(from);
            p.teleport(from.clone().setDirection(p.getLocation().getDirection()), PlayerTeleportEvent.TeleportCause.PLUGIN);
            p.sendActionBar(Component.text("Walled off until that home is back online.", NamedTextColor.RED));
        }
    }

    /**
     * Whether a move from outside a wall ends in it or passes through it: points every half block
     * along the way are checked, so a fast elytra or minecart cannot hop over a corner.
     */
    boolean walledAlong(Location from, Location to, UUID player) {
        if (walledAt(from, player) != null) return false; // already inside: the push out handles it
        if (walledAt(to, player) != null) return true;
        double dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        int steps = (int) Math.ceil(Math.sqrt(dx * dx + dz * dz) * 2);
        for (int i = 1; i < steps; i++) {
            Location l = from.clone().add(dx * i / steps, 0, dz * i / steps);
            if (walledAt(l, player) != null) return true;
        }
        return false;
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        // Pearls, chorus fruit, /tp by others, and portals (PlayerPortalEvent is a teleport).
        if (e.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN) return; // our own push out, and other plugins
        if (walledAt(e.getTo(), e.getPlayer().getUniqueId()) != null) {
            e.setCancelled(true);
            e.getPlayer().sendActionBar(Component.text("Walled off until that home is back online.", NamedTextColor.RED));
        }
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPortal(EntityPortalEvent e) {
        if (e.getTo() != null && sealedAt(e.getTo()) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onVehicle(org.bukkit.event.vehicle.VehicleEnterEvent e) {
        if (!canChange(who(e.getEntered()), e.getVehicle().getLocation())) e.setCancelled(true);
    }

    /** Every second: freeze mobs in sealed areas, wake them when open, push players out of walls. */
    private void tick() {
        List<Box> now = boxes;
        for (World w : Bukkit.getWorlds()) {
            String dim = Ids.dimension(w);
            boolean any = now.stream().anyMatch(b -> b.sealed() && b.dimension().equals(dim));
            for (Mob m : w.getEntitiesByClass(Mob.class)) {
                boolean frozen = m.getScoreboardTags().contains(FROZEN_TAG);
                boolean in = any && sealedAt(m.getLocation()) != null && !m.getScoreboardTags().contains(RemotePlayers.TAG);
                if (in) {
                    if (!frozen) m.addScoreboardTag(FROZEN_TAG);
                    if (m.isAware()) m.setAware(false); // again if shared mobs woke it
                    m.setTarget(null);
                } else if (frozen) {
                    m.removeScoreboardTag(FROZEN_TAG);
                    if (!plugin.mobs().isCopy(m)) m.setAware(true);
                }
            }
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            Box b = walledAt(p.getLocation(), p.getUniqueId());
            if (b == null) continue;
            if (p.isInsideVehicle()) p.leaveVehicle();
            Location out = outside(b, p.getLocation());
            p.teleport(out, PlayerTeleportEvent.TeleportCause.PLUGIN);
            p.sendMessage(Component.text("You were moved out of " + b.home() + "'s area: it is walled off until that home is back online.", NamedTextColor.GOLD));
        }
    }

    /** The nearest safe spot just outside the box, on the ground. */
    static Location outside(Box b, Location at) {
        int x = at.getBlockX(), z = at.getBlockZ();
        int dw = x - b.x1() + 1, de = b.x2() - x + 1, dn = z - b.z1() + 1, ds = b.z2() - z + 1;
        int min = Math.min(Math.min(dw, de), Math.min(dn, ds));
        int nx = x, nz = z;
        if (min == dw) nx = b.x1() - 2;
        else if (min == de) nx = b.x2() + 2;
        else if (min == dn) nz = b.z1() - 2;
        else nz = b.z2() + 2;
        World w = at.getWorld();
        int y;
        if (w.getEnvironment() == World.Environment.NETHER) {
            y = at.getBlockY();
            for (int dy = 0; dy < 64; dy++) {
                if (safe(w, nx, at.getBlockY() + dy, nz)) { y = at.getBlockY() + dy; break; }
                if (safe(w, nx, at.getBlockY() - dy, nz)) { y = at.getBlockY() - dy; break; }
            }
        } else {
            y = w.getHighestBlockYAt(nx, nz, HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1;
        }
        return new Location(w, nx + 0.5, y, nz + 0.5, at.getYaw(), at.getPitch());
    }

    private static boolean safe(World w, int x, int y, int z) {
        return w.getBlockAt(x, y - 1, z).getType().isSolid() && w.getBlockAt(x, y, z).isPassable() && w.getBlockAt(x, y + 1, z).isPassable();
    }

    private static boolean near(Box b, Location l, int within) {
        if (!Ids.dimension(l.getWorld()).equals(b.dimension())) return false;
        int x = l.getBlockX(), z = l.getBlockZ();
        return x >= b.x1() - within && x <= b.x2() + within && z >= b.z1() - within && z <= b.z2() + within;
    }

    private static final Particle.DustOptions RED = new Particle.DustOptions(Color.fromRGB(220, 30, 30), 1.6f);

    /** Red dust on the wall faces near each player who is kept out. Only that player sees it. */
    private void drawWalls() {
        List<Box> now = boxes;
        if (now.stream().noneMatch(Box::walled)) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            Location l = p.getLocation();
            for (Box b : now) {
                if (!b.walled() || b.home().equals(homes.get(p.getUniqueId())) || !near(b, l, SHOW_WALL_WITHIN)) continue;
                int px = l.getBlockX(), py = l.getBlockY(), pz = l.getBlockZ();
                for (int y = py - 4; y <= py + 6; y += 2) {
                    for (int d = -12; d <= 12; d += 2) {
                        // The four faces, each only along its stretch near the player.
                        face(p, b.x1(), y, pz + d, b, l);
                        face(p, b.x2() + 1, y, pz + d, b, l);
                        face(p, px + d, y, b.z1(), b, l);
                        face(p, px + d, y, b.z2() + 1, b, l);
                    }
                }
            }
        }
    }

    private static void face(Player p, double x, double y, double z, Box b, Location l) {
        if (x < b.x1() || x > b.x2() + 1 || z < b.z1() || z > b.z2() + 1) return;
        double dx = x - l.getX(), dz = z - l.getZ();
        if (dx * dx + dz * dz > SHOW_WALL_WITHIN * SHOW_WALL_WITHIN) return;
        p.spawnParticle(Particle.DUST, x, y, z, 1, 0, 0, 0, 0, RED);
    }

    // ---- status and test helpers ----

    List<String> status() {
        if (boxes.isEmpty()) return List.of("Protected areas: none");
        return boxes.stream().map(b -> "Area " + b.home() + " " + b.dimension() + " x " + b.x1() + ".." + b.x2() + " z " + b.z1() + ".." + b.z2()
                + (b.walled() ? " WALLED" : b.sealed() ? " SEALED" : " open")).toList();
    }
}
