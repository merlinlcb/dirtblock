package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.Hit;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.inventory.ItemStack;

import java.util.UUID;

/**
 * Hits between homes. Each hit is decided by the target's home: a player's own home, or the
 * home running the mob. The attacker sees the hurt flash at once; the damage, knockback and
 * death come from the deciding home.
 */
final class Combat implements Listener {
    private final DirtblockPlugin plugin;
    private final Runners runners;
    private final SharedMobs mobs;
    long sent, applied;

    Combat(DirtblockPlugin plugin, Runners runners, SharedMobs mobs) {
        this.plugin = plugin;
        this.runners = runners;
        this.mobs = mobs;
    }

    /** A player here swings at a remote player or a copy of a mob another home runs. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAttack(PrePlayerAttackEntityEvent e) {
        if (!e.willAttack()) return;
        Entity t = e.getAttacked();
        UUID target = plugin.remote().playerOf(t);
        String home;
        if (target != null) {
            home = plugin.remote().homeOf(target);
        } else if (SharedMobs.shared(t) && mobs.isCopy(t)) {
            target = t.getUniqueId();
            home = runners.runner(Runners.Key.of(t.getLocation()));
        } else {
            return;
        }
        Player p = e.getPlayer();
        e.setCancelled(true);
        float damage = attackDamage(p);
        p.resetCooldown();
        ((LivingEntity) t).playHurtAnimation(p.getLocation().getYaw() - t.getLocation().getYaw());
        send(p.getUniqueId(), target, damage, "player", p.getLocation(), home == null ? "" : home);
    }

    /** Roughly what vanilla would do: the weapon, the swing's charge, a critical hit, sharpness. */
    static float attackDamage(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.ATTACK_DAMAGE);
        double base = a == null ? 1 : a.getValue();
        float charge = p.getAttackCooldown();
        double d = base * (0.2 + charge * charge * 0.8);
        ItemStack hand = p.getInventory().getItemInMainHand();
        int sharp = hand.getEnchantmentLevel(Enchantment.SHARPNESS);
        if (sharp > 0) d += (0.5 * sharp + 0.5) * charge;
        boolean crit = charge > 0.9f && p.getFallDistance() > 0 && !p.isOnGround() && !p.isSprinting()
                && !p.isInsideVehicle() && !p.isClimbing() && !p.isInWater();
        if (crit) d *= 1.5;
        return (float) d;
    }

    /**
     * Damage to a remote player's mannequin here (a mob, an arrow, an explosion): cancelled, and
     * sent to the player's own home. Damage to a mob copy from a player's arrow goes to the
     * home running the mob. Other damage to copies is left to that home.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onDamage(EntityDamageEvent e) {
        if (plugin.maintenance().on()) return; // frozen: Maintenance cancels it, and no hit goes out
        Entity t = e.getEntity();
        UUID player = plugin.remote().playerOf(t);
        boolean copy = player == null && SharedMobs.shared(t) && mobs.isCopy(t);
        if (player == null && !copy) {
            if (t.getScoreboardTags().contains(RemotePlayers.TAG)) e.setCancelled(true); // a stray mannequin
            return;
        }
        e.setCancelled(true);
        Entity by = e instanceof EntityDamageByEntityEvent d ? d.getDamager() : null;
        Entity source = by;
        if (by instanceof Projectile pr && pr.getShooter() instanceof Entity shooter) source = shooter;
        if (source instanceof Mannequin || (source != null && source.getScoreboardTags().contains(RemotePlayers.TAG))) return;
        if (copy) {
            if (!(source instanceof Player)) return; // the runner works out everything else itself
            send(source.getUniqueId(), t.getUniqueId(), (float) e.getDamage(), e.getCause().name(),
                    (by == null ? source : by).getLocation(), runners.runner(Runners.Key.of(t.getLocation())));
            ((LivingEntity) t).playHurtAnimation(0);
            return;
        }
        // Only what comes from something here: the player's home works out falls, fire and drowning.
        boolean explosion = e.getCause() == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                || e.getCause() == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION;
        if (source == null && !explosion) return;
        if (source instanceof Mob m && mobs.isCopy(m)) return; // that mob's home sends its hits
        String home = plugin.remote().homeOf(player);
        Location from = by != null ? by.getLocation() : t.getLocation();
        send(source == null ? null : source.getUniqueId(), player, (float) e.getDamage(), e.getCause().name(), from,
                home == null ? "" : home);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCombust(EntityCombustEvent e) {
        if (e.getEntity().getScoreboardTags().contains(RemotePlayers.TAG)) e.setCancelled(true);
    }

    private void send(UUID attacker, UUID target, float damage, String cause, Location from, String home) {
        Hit.Builder h = Hit.newBuilder().setHitId(Ids.bytes(UUID.randomUUID()))
                .setTargetId(Ids.bytes(target)).setDamage(damage).setCause(cause)
                .setDimension(Ids.dimension(from.getWorld())).setFromX(from.getX()).setFromZ(from.getZ())
                .setTargetHome(home);
        if (attacker != null) h.setAttackerId(Ids.bytes(attacker));
        plugin.link().send(Envelope.newBuilder().setHit(h).build(), true);
        sent++;
        if (plugin.debug) plugin.getLogger().info("hit " + target + " for " + damage + " (" + cause + ") -> " + home);
    }

    /** A hit from another home: apply it if the target is a player here or a mob this home runs. */
    void receive(Hit h) {
        UUID target = Ids.uuid(h.getTargetId());
        if (target == null) return;
        Entity attacker = h.getAttackerId().isEmpty() ? null : Bukkit.getEntity(Ids.uuid(h.getAttackerId()));
        if (attacker == null && !h.getAttackerId().isEmpty()) attacker = plugin.remote().mannequin(Ids.uuid(h.getAttackerId()));
        LivingEntity t = Bukkit.getPlayer(target);
        if (t == null) {
            Entity e = Bukkit.getEntity(target);
            if (!(e instanceof Mob m) || mobs.isCopy(m)) return;
            t = m;
        }
        boolean explosion = h.getCause().contains("EXPLOSION");
        if (explosion) {
            t.damage(h.getDamage(), DamageSource.builder(DamageType.EXPLOSION).build());
        } else if (attacker instanceof LivingEntity le) {
            t.damage(h.getDamage(), le);
        } else {
            t.damage(h.getDamage());
        }
        if (attacker == null || explosion) {
            double dx = t.getX() - h.getFromX(), dz = t.getZ() - h.getFromZ();
            double len = Math.hypot(dx, dz);
            if (len > 1e-3) t.knockback(0.4, -dx / len, -dz / len);
        }
        // A mob hit by someone at another home fights back at their mannequin.
        if (t instanceof Mob m && attacker instanceof LivingEntity le && m instanceof Enemy && m.getTarget() == null) m.setTarget(le);
        applied++;
    }

    /** Every second: hostile mobs this home runs go after the nearest player, remote ones too. */
    void tick() {
        for (Mannequin man : plugin.remote().mannequins()) {
            if (!man.isValid()) continue;
            for (Entity e : man.getNearbyEntities(16, 8, 16)) {
                if (!(e instanceof Mob m) || !(m instanceof Enemy) || mobs.isCopy(m) || m.getTarget() != null) continue;
                if (!SharedMobs.shared(m) || !runners.runsHere(m)) continue;
                double dm = m.getLocation().distanceSquared(man.getLocation());
                boolean closerPlayer = false;
                for (Player p : m.getWorld().getPlayers()) {
                    if (p.getGameMode() == org.bukkit.GameMode.SURVIVAL || p.getGameMode() == org.bukkit.GameMode.ADVENTURE) {
                        if (p.getLocation().distanceSquared(m.getLocation()) <= dm) closerPlayer = true;
                    }
                }
                if (!closerPlayer && m.hasLineOfSight(man)) m.setTarget(man);
            }
        }
    }

    /** Test helper: hit a mob as if a player here had, through the same path a real swing takes. */
    String testHit(UUID target, float damage) {
        Entity t = Bukkit.getEntity(target);
        if (t == null) return "No such mob here";
        if (!mobs.isCopy(t)) {
            if (t instanceof LivingEntity le) le.damage(damage);
            return "HIT local";
        }
        String home = runners.runner(Runners.Key.of(t.getLocation()));
        send(null, target, damage, "player", t.getLocation(), home == null ? "" : home);
        return "HIT sent to " + home;
    }

    String status() {
        return "Hits: " + sent + " sent, " + applied + " applied here";
    }
}
