package com.merlinlcb.dirtblock;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.*;

/**
 * Maintenance mode: the sync service lost contact with every other home and this home's internet
 * is down. The world freezes (ticks stop) and players can look around and chat, but nothing
 * changes; new players are turned away. Ends when the sync service has caught up again.
 */
final class Maintenance implements Listener {
    private final DirtblockPlugin plugin;
    private volatile boolean on;
    private boolean froze; // we froze the ticks (so we unfreeze only what we froze)
    private final BossBar bar = BossBar.bossBar(Component.text("Connection lost, waiting to reconnect", NamedTextColor.RED),
            1f, BossBar.Color.RED, BossBar.Overlay.PROGRESS);

    Maintenance(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    boolean on() {
        return on;
    }

    /** From the sync service (any thread). */
    void set(boolean now, String reason) {
        Bukkit.getScheduler().runTask(plugin, () -> apply(now, reason));
    }

    private void apply(boolean now, String reason) {
        if (now == on) return;
        on = now;
        var ticks = Bukkit.getServerTickManager();
        if (now) {
            plugin.getLogger().warning("Maintenance mode on: " + reason);
            if (!ticks.isFrozen()) {
                ticks.setFrozen(true);
                froze = true;
            }
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.showBossBar(bar);
                p.showTitle(Title.title(Component.text("Connection lost", NamedTextColor.RED),
                        Component.text("Waiting to reconnect; nothing changes until then")));
            }
        } else {
            plugin.getLogger().info("Maintenance mode off: " + reason);
            if (froze) {
                ticks.setFrozen(false);
                froze = false;
            }
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.hideBossBar(bar);
                p.sendActionBar(Component.text("Reconnected; the world runs again", NamedTextColor.GREEN));
            }
        }
    }

    private void stop(Cancellable e) {
        if (on) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onLogin(AsyncPlayerPreLoginEvent e) {
        if (on) {
            e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text(
                    "This home is in maintenance mode: it lost contact with the other homes. Try again soon, or join another home."));
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (on) e.getPlayer().showBossBar(bar);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onMove(PlayerMoveEvent e) {
        // Looking around is fine; moving is a change.
        if (on && e.hasChangedPosition()) {
            e.setTo(e.getFrom().setDirection(e.getTo().getDirection()));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST) public void a(BlockBreakEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void b(BlockPlaceEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void c(PlayerInteractEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void d(PlayerInteractEntityEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void f(EntityDamageEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void g(PlayerDropItemEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void h(EntityPickupItemEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void i(InventoryClickEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void j(InventoryDragEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void k(PlayerBucketEmptyEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void l(PlayerBucketFillEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void m(FoodLevelChangeEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void n(PlayerSwapHandItemsEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void o(HangingBreakEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void p(HangingPlaceEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void q(PlayerArmorStandManipulateEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void r(PlayerItemConsumeEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void s(ProjectileLaunchEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void t(PlayerPortalEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void u(EntityExplodeEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void v(BlockExplodeEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void w(BlockIgniteEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void x(PlayerEditBookEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void y(SignChangeEvent e) { stop(e); }
    @EventHandler(priority = EventPriority.LOWEST) public void z(PlayerToggleFlightEvent e) { stop(e); }
}
