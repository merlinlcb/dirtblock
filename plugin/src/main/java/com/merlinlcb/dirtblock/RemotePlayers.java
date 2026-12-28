package com.merlinlcb.dirtblock;

import com.destroystokyo.paper.event.server.PaperServerListPingEvent;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.merlinlcb.dirtblock.proto.PlayerAction;
import com.merlinlcb.dirtblock.proto.PlayerPose;
import com.merlinlcb.dirtblock.proto.PlayerPresence;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.TreeMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Players at other homes, shown here as Mannequins. They are never saved to the world
 * (setPersistent(false)) and carry a scoreboard tag so a crash can't leave one behind.
 * They are also entries in the tab list (TabList), and named in its footer.
 */
final class RemotePlayers implements Listener {
    static final String TAG = "dirtblock-remote";

    /** display: the name as shown at their home (a nickname); hidden: vanished there, so not shown here. */
    private record Info(String name, String home, String skinValue, String skinSignature, Component display, boolean hidden) {}

    /** Read off the main thread too (a login is checked before the player joins). */
    private final Map<UUID, Info> info = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, Mannequin> shown = new HashMap<>();
    /** Where each remote player is, shown here or not: the home of the nearest player runs each area. */
    record Spot(String home, World world, double x, double y, double z) {}
    private final Map<UUID, Spot> spots = new HashMap<>();
    private final TabList tab;
    /** The last pose of each remote player, to show them when their chunk loads here later. */
    private final Map<UUID, PlayerPose> lastPose = new HashMap<>();

    RemotePlayers(java.util.logging.Logger log) {
        tab = new TabList(log);
    }

    private static TabList.Entry entry(UUID id, Info i) {
        return new TabList.Entry(id, i.name, i.display
                .append(Component.text(" (" + i.home + ")", NamedTextColor.GRAY)), i.skinValue, i.skinSignature);
    }

    private List<TabList.Entry> entries() {
        List<TabList.Entry> out = new ArrayList<>();
        info.forEach((id, i) -> { if (!i.hidden) out.add(entry(id, i)); });
        return out;
    }

    private void untab(java.util.Collection<UUID> ids) {
        tab.remove(new ArrayList<>(Bukkit.getOnlinePlayers()), ids);
    }

    /** Test helper: the tab-list packets for everyone at other homes, built and encoded. */
    String tabTest() {
        return tab.selfTest(entries());
    }

    java.util.Collection<Spot> spots() { return spots.values(); }

    /** The player a mannequin here stands for, or null if it is not one. */
    UUID playerOf(Entity e) {
        if (!(e instanceof Mannequin) || !e.getScoreboardTags().contains(TAG)) return null;
        for (Map.Entry<UUID, Mannequin> m : shown.entrySet()) if (m.getValue().equals(e)) return m.getKey();
        return null;
    }

    Mannequin mannequin(UUID id) {
        Mannequin m = shown.get(id);
        return m != null && m.isValid() ? m : null;
    }

    java.util.Collection<Mannequin> mannequins() { return shown.values(); }

    /** Creative and spectator players are left alone by mobs, as they would be at their own home. */
    private static boolean calm(PlayerPose p) {
        String g = p.getGameMode();
        return g.equals("CREATIVE") || g.equals("SPECTATOR");
    }

    /** Twice a second: mobs chasing a creative player's mannequin give up. Mobs pick targets in ways
     *  that do not all raise a target event, so this catches what onTarget misses. */
    void calm() {
        for (Map.Entry<UUID, Mannequin> s : shown.entrySet()) {
            Mannequin m = s.getValue();
            PlayerPose p = lastPose.get(s.getKey());
            if (p == null || !calm(p) || !m.isValid()) continue;
            for (Entity e : m.getNearbyEntities(48, 48, 48)) {
                if (e instanceof Mob mob && m.equals(mob.getTarget())) mob.setTarget(null);
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onTarget(org.bukkit.event.entity.EntityTargetLivingEntityEvent e) {
        UUID id = playerOf(e.getTarget());
        if (id == null) return;
        PlayerPose p = lastPose.get(id);
        if (p != null && calm(p)) e.setCancelled(true);
    }

    /** A player at another home by name (any case), or null. */
    UUID byName(String name) {
        for (Map.Entry<UUID, Info> e : info.entrySet()) if (e.getValue().name.equalsIgnoreCase(name)) return e.getKey();
        return null;
    }

    /** Homes that have someone playing right now, for Tab. */
    List<String> homes() {
        return info.values().stream().map(i -> i.home).distinct().sorted().toList();
    }

    String nameOf(UUID id) {
        Info i = info.get(id);
        return i == null ? null : i.name;
    }

    /** Where a player at another home was last seen, or null. */
    Location where(UUID id) {
        PlayerPose p = lastPose.get(id);
        World w = p == null ? null : Ids.world(p.getDimension());
        return w == null ? null : new Location(w, p.getX(), p.getY(), p.getZ(), p.getHeadYaw(), p.getPitch());
    }

    /** The home this player is playing at right now, if it is another one. Safe off the main thread. */
    String homeOf(UUID id) {
        Info i = info.get(id);
        return i == null ? null : i.home;
    }

    /** One account plays at one home at a time: their home controls their position and inventory. */
    @EventHandler
    public void onPreLogin(org.bukkit.event.player.AsyncPlayerPreLoginEvent e) {
        String home = homeOf(e.getUniqueId());
        if (home != null) {
            e.disallow(org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    Component.text("You are already playing at " + home + ". Leave there first."));
        }
    }

    int count() {
        return (int) info.values().stream().filter(i -> !i.hidden).count();
    }

    Map<UUID, String> list() {
        Map<UUID, String> out = new HashMap<>();
        info.forEach((id, i) -> out.put(id, i.name + " @ " + i.home));
        return out;
    }

    /** The server list counts and names players at every home, not just this one. */
    @EventHandler
    public void onPing(PaperServerListPingEvent e) {
        if (count() == 0) return;
        e.setNumPlayers(e.getNumPlayers() + count());
        if (e.shouldHidePlayers()) return;
        info.forEach((id, i) -> {
            if (!i.hidden && e.getListedPlayers().size() < 12) {
                e.getListedPlayers().add(new PaperServerListPingEvent.ListedPlayerInfo(i.name + " (" + i.home + ")", id));
            }
        });
    }

    /**
     * Someone here came near a remote player who is standing still (no new poses): show them where
     * they last were, without waiting for them to move.
     */
    @EventHandler
    public void onChunkLoad(org.bukkit.event.world.ChunkLoadEvent e) {
        if (lastPose.isEmpty()) return;
        int cx = e.getChunk().getX(), cz = e.getChunk().getZ();
        World w = e.getWorld();
        for (Map.Entry<UUID, Spot> s : spots.entrySet()) {
            Spot sp = s.getValue();
            if (sp.world() != w || ((int) Math.floor(sp.x()) >> 4) != cx || ((int) Math.floor(sp.z()) >> 4) != cz) continue;
            if (mannequin(s.getKey()) != null) continue;
            PlayerPose p = lastPose.get(s.getKey());
            // Not now: spawning an entity while the chunk is still being loaded is not allowed.
            if (p != null) Bukkit.getScheduler().runTask(Bukkit.getPluginManager().getPlugin("Dirtblock"), () -> {
                if (lastPose.get(s.getKey()) == p && mannequin(s.getKey()) == null) pose(p);
            });
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        showFooter(e.getPlayer());
        tab.add(List.of(e.getPlayer()), entries());
    }

    /** The tab list's footer names who is playing at the other homes. */
    private void refreshFooters() {
        for (Player p : Bukkit.getOnlinePlayers()) showFooter(p);
    }

    private void showFooter(Player p) {
        if (count() == 0) {
            p.sendPlayerListFooter(Component.empty());
            return;
        }
        Map<String, StringBuilder> byHome = new TreeMap<>();
        info.values().forEach(i -> {
            if (i.hidden) return;
            StringBuilder b = byHome.computeIfAbsent(i.home, h -> new StringBuilder());
            if (!b.isEmpty()) b.append(", ");
            b.append(i.name);
        });
        Component footer = Component.text(count() + " playing at other homes", NamedTextColor.GRAY);
        for (Map.Entry<String, StringBuilder> e : byHome.entrySet()) {
            footer = footer.append(Component.newline())
                    .append(Component.text(e.getKey() + ": ", NamedTextColor.DARK_GREEN))
                    .append(Component.text(e.getValue().toString(), NamedTextColor.WHITE));
        }
        p.sendPlayerListFooter(footer);
    }

    /** Remove mannequins left over from an earlier run. */
    void sweep() {
        for (World w : Bukkit.getWorlds()) {
            for (Entity e : w.getEntitiesByClass(Mannequin.class)) {
                if (e.getScoreboardTags().contains(TAG)) e.remove();
            }
        }
    }

    void presence(PlayerPresence p) {
        UUID id = Ids.uuid(p.getPlayerId());
        if (id == null) return;
        if (!p.getOnline()) {
            if (info.remove(id) != null) {
                refreshFooters();
                untab(List.of(id));
            }
            spots.remove(id);
            lastPose.remove(id);
            despawn(id);
            return;
        }
        if (Bukkit.getPlayer(id) != null) return; // The same account is playing here.
        Info next = new Info(p.getName(), p.getHomeId(), p.getSkinValue(), p.getSkinSignature(),
                Ids.component(p.getDisplay(), p.getName()), p.getHidden());
        Info prev = info.put(id, next);
        if (!next.equals(prev)) {
            refreshFooters();
            if (next.hidden) {
                untab(List.of(id));
                despawn(id);
                return;
            }
            tab.add(new ArrayList<>(Bukkit.getOnlinePlayers()), List.of(entry(id, next)));
            PlayerPose last = lastPose.get(id);
            if (prev != null && prev.hidden && last != null) pose(last); // shown again: where they stand
        }
        Mannequin m = shown.get(id);
        if (m != null && !next.equals(prev)) dress(m, id, next);
    }

    void pose(PlayerPose p) {
        UUID id = Ids.uuid(p.getPlayerId());
        if (id == null) return;
        Info i = info.get(id);
        if (i == null) return; // No presence yet: wait for it.
        World w = Ids.world(p.getDimension());
        if (w == null) return;
        Location loc = new Location(w, p.getX(), p.getY(), p.getZ(), p.getHeadYaw(), p.getPitch());
        spots.put(id, new Spot(i.home, w, p.getX(), p.getY(), p.getZ()));
        lastPose.put(id, p);
        Mannequin m = shown.get(id);
        if (p.getGameMode().equals("SPECTATOR") || i.hidden) {
            // Spectators are invisible and untouchable: show nothing.
            if (m != null) despawn(id);
            return;
        }

        if (!w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
            // Nobody here can see that spot; don't load chunks just to show them.
            if (m != null) despawn(id);
            return;
        }
        if (m != null && (!m.isValid() || m.getWorld() != w)) {
            m.remove();
            m = null;
        }
        if (m == null) {
            m = w.spawn(loc, Mannequin.class, e -> {
                e.setPersistent(false);
                e.addScoreboardTag(TAG);
                // Not invulnerable: mobs here must be able to see and attack them. Damage is
                // cancelled and sent to the player's own home (Combat).
                e.setImmovable(true);
                e.setGravity(false);
                e.setSilent(true);
                e.setCollidable(false);
                dress(e, id, i);
            });
            shown.put(id, m);
        } else {
            m.teleport(loc);
        }
        // Mobs never pick an invulnerable target and drop one that becomes so: creative players are
        // left alone, as at their own home. (Hits on mannequins go to the player's home anyway.)
        boolean inv = calm(p);
        if (m.isInvulnerable() != inv) m.setInvulnerable(inv);
        m.setBodyYaw(p.getYaw());
        Pose pose = parsePose(p.getPose());
        if (m.getPose() != pose) m.setPose(pose, true);
    }

    void action(PlayerAction a) {
        UUID id = Ids.uuid(a.getPlayerId());
        Mannequin m = id == null ? null : shown.get(id);
        if (m == null || !m.isValid()) return;
        switch (a.getAction()) {
            case "swing" -> m.swingMainHand();
            case "swing_off" -> m.swingOffHand();
            case "death" -> {
                // The mannequin really dies here (the tilt and the puff), dropping nothing (onDeath);
                // the player's next pose, after they respawn, makes a new one.
                shown.remove(id);
                m.getWorld().playSound(m.getLocation(), Sound.ENTITY_PLAYER_DEATH, SoundCategory.PLAYERS, 1, 1);
                m.getEquipment().clear();
                m.setInvulnerable(false);
                m.setHealth(0);
            }
            case "equipment" -> {
                ItemStack[] items = ItemStack.deserializeItemsFromBytes(a.getEquipment().toByteArray());
                if (items.length < 6) return;
                EntityEquipment eq = m.getEquipment();
                eq.setItemInMainHand(items[0]);
                eq.setItemInOffHand(items[1]);
                eq.setHelmet(items[2]);
                eq.setChestplate(items[3]);
                eq.setLeggings(items[4]);
                eq.setBoots(items[5]);
            }
            default -> {
                if (a.getAction().startsWith("hurt:")) {
                    m.playHurtAnimation(0);
                    m.getWorld().playSound(m.getLocation(), hurtSound(a.getAction().substring(5)), SoundCategory.PLAYERS, 1, 1);
                }
            }
        }
    }

    /** The sound a player makes when hurt this way (the mannequin itself is silent). */
    static Sound hurtSound(String cause) {
        return switch (cause) {
            case "FIRE", "FIRE_TICK", "LAVA", "HOT_FLOOR", "CAMPFIRE" -> Sound.ENTITY_PLAYER_HURT_ON_FIRE;
            case "DROWNING" -> Sound.ENTITY_PLAYER_HURT_DROWN;
            case "FREEZE" -> Sound.ENTITY_PLAYER_HURT_FREEZE;
            case "FALL" -> Sound.ENTITY_PLAYER_BIG_FALL;
            case "CONTACT" -> Sound.ENTITY_PLAYER_HURT_SWEET_BERRY_BUSH;
            default -> Sound.ENTITY_PLAYER_HURT;
        };
    }

    /** A mannequin's death (above) leaves nothing behind. */
    @org.bukkit.event.EventHandler
    public void onDeath(org.bukkit.event.entity.EntityDeathEvent e) {
        if (!e.getEntity().getScoreboardTags().contains(TAG)) return;
        e.getDrops().clear();
        e.setDroppedExp(0);
        e.setShouldPlayDeathSound(false); // played above
    }

    /** A home left: remove everyone who was playing there. */
    void homeGone(String home) {
        List<UUID> gone = new ArrayList<>();
        Iterator<Map.Entry<UUID, Info>> it = info.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Info> e = it.next();
            if (e.getValue().home.equals(home)) {
                despawn(e.getKey());
                spots.remove(e.getKey());
                lastPose.remove(e.getKey());
                gone.add(e.getKey());
                it.remove();
            }
        }
        refreshFooters();
        untab(gone);
    }

    /** The sync link dropped: we no longer know who is where. */
    void clear() {
        for (UUID id : shown.keySet().toArray(UUID[]::new)) despawn(id);
        boolean had = !info.isEmpty();
        untab(new ArrayList<>(info.keySet()));
        info.clear();
        spots.clear();
        lastPose.clear();
        if (had) refreshFooters();
    }

    /** A local player joined with the same account as a remote one. */
    void localJoined(UUID id) {
        if (info.remove(id) != null) {
            refreshFooters();
            untab(List.of(id));
        }
        spots.remove(id);
        lastPose.remove(id);
        despawn(id);
    }

    private void despawn(UUID id) {
        Mannequin m = shown.remove(id);
        if (m != null) m.remove();
    }

    private static void dress(Mannequin m, UUID id, Info i) {
        ResolvableProfile.Builder b = ResolvableProfile.resolvableProfile().name(i.name).uuid(id);
        if (!i.skinValue.isEmpty()) {
            b.addProperty(new ProfileProperty("textures", i.skinValue,
                    i.skinSignature.isEmpty() ? null : i.skinSignature));
        }
        m.setProfile(b.build());
        m.customName(i.display);
        m.setCustomNameVisible(true);
        m.setDescription(Component.text("at " + i.home, NamedTextColor.GRAY));
    }

    private static Pose parsePose(String s) {
        try {
            Pose p = Pose.valueOf(s);
            return Mannequin.validPoses().contains(p) ? p : Pose.STANDING;
        } catch (IllegalArgumentException e) {
            return Pose.STANDING;
        }
    }
}
