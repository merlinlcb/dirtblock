package com.merlinlcb.dirtblock;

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
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Players at other homes, shown here as Mannequins. They are never saved to the world
 * (setPersistent(false)) and carry a scoreboard tag so a crash can't leave one behind.
 */
final class RemotePlayers {
    static final String TAG = "dirtblock-remote";

    private record Info(String name, String home, String skinValue, String skinSignature) {}

    private final Map<UUID, Info> info = new HashMap<>();
    private final Map<UUID, Mannequin> shown = new HashMap<>();

    int count() {
        return info.size();
    }

    Map<UUID, String> list() {
        Map<UUID, String> out = new HashMap<>();
        info.forEach((id, i) -> out.put(id, i.name + " @ " + i.home));
        return out;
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
            info.remove(id);
            despawn(id);
            return;
        }
        if (Bukkit.getPlayer(id) != null) return; // The same account is playing here.
        Info next = new Info(p.getName(), p.getHomeId(), p.getSkinValue(), p.getSkinSignature());
        Info prev = info.put(id, next);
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
        Mannequin m = shown.get(id);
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
                e.setInvulnerable(true);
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
            default -> {}
        }
    }

    /** A home left: remove everyone who was playing there. */
    void homeGone(String home) {
        Iterator<Map.Entry<UUID, Info>> it = info.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Info> e = it.next();
            if (e.getValue().home.equals(home)) {
                despawn(e.getKey());
                it.remove();
            }
        }
    }

    /** The sync link dropped: we no longer know who is where. */
    void clear() {
        for (UUID id : shown.keySet().toArray(UUID[]::new)) despawn(id);
        info.clear();
    }

    /** A local player joined with the same account as a remote one. */
    void localJoined(UUID id) {
        info.remove(id);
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
        m.customName(Component.text(i.name));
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
