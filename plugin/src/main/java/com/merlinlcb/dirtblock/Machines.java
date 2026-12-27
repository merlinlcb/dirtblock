package com.merlinlcb.dirtblock;

import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.inventory.BrewEvent;
import org.bukkit.event.inventory.BrewingStandFuelEvent;
import org.bukkit.event.inventory.FurnaceBurnEvent;
import org.bukkit.event.inventory.FurnaceSmeltEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.Inventory;

/**
 * Crops, machines and the world changing by itself run only at the home that runs that chunk
 * (see {@link Runners}); every other home cancels them and copies the result, which arrives as
 * ordinary block and container changes. Without this, wheat would grow at both homes on its own
 * dice and hoppers would move the same items twice.
 *
 * Player actions are never cancelled here: a player's own home decides what they do.
 */
final class Machines implements Listener {
    private final DirtblockPlugin plugin;
    private final Runners runners;
    private long cancelled, captured;

    Machines(DirtblockPlugin plugin, Runners runners) {
        this.plugin = plugin;
        this.runners = runners;
    }

    private boolean notHere(Block b, Cancellable e) {
        if (runners.runsHere(b)) return false;
        e.setCancelled(true);
        cancelled++;
        return true;
    }

    // ---- not ours: cancel ---------------------------------------------------------------------

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void grow(BlockGrowEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void spread(BlockSpreadEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void tree(StructureGrowEvent e) {
        if (e.isFromBonemeal() && e.getPlayer() != null) return;
        notHere(e.getLocation().getBlock(), e);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void decay(LeavesDecayEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void moisture(MoistureChangeEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void fade(BlockFadeEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void form(BlockFormEvent e) {
        if (e instanceof EntityBlockFormEvent f && f.getEntity() instanceof Player) return; // frost walker
        notHere(e.getBlock(), e);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void ignite(BlockIgniteEvent e) {
        switch (e.getCause()) {
            case SPREAD, LAVA, LIGHTNING -> notHere(e.getBlock(), e);
            default -> { }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void burn(BlockBurnEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void pistonOut(BlockPistonExtendEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void pistonIn(BlockPistonRetractEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void dispense(BlockDispenseEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void furnaceBurn(FurnaceBurnEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void smelt(FurnaceSmeltEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void brew(BrewEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void brewFuel(BrewingStandFuelEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void crafter(CrafterCraftEvent e) { notHere(e.getBlock(), e); }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void move(InventoryMoveItemEvent e) {
        Block b = block(e.getInitiator());
        if (b == null) b = block(e.getSource());
        if (b != null) notHere(b, e);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void hopperPickup(InventoryPickupItemEvent e) {
        Block b = block(e.getInventory());
        if (b != null) notHere(b, e);
    }

    // ---- ours: share what changed -------------------------------------------------------------
    // Block changes go through LocalWatcher.touch (it reads the block now and sends the difference
    // next tick); container changes through SharedContainers.capture, taker "machine".

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void grown(BlockGrowEvent e) { plugin.watcher().touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void spreaded(BlockSpreadEvent e) {
        plugin.watcher().touch(e.getBlock(), null);
        plugin.watcher().touch(e.getSource(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void treeGrown(StructureGrowEvent e) {
        if (e.isFromBonemeal()) return; // LocalWatcher.onTreeGrow has it
        plugin.watcher().touch(e.getLocation().getBlock(), null);
        for (BlockState s : e.getBlocks()) plugin.watcher().touch(s.getBlock(), null);
    }

    /** Wire, lamps, repeaters, torches, powered doors: the home running the chunk shares the result. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void powered(org.bukkit.event.block.BlockRedstoneEvent e) {
        if (e.getOldCurrent() == e.getNewCurrent() || !runners.runsHere(e.getBlock())) return;
        plugin.watcher().touch(e.getBlock(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void moistened(MoistureChangeEvent e) { plugin.watcher().touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void moved(InventoryMoveItemEvent e) {
        Block from = block(e.getSource());
        if (from != null) {
            captured++;
            plugin.containers().capture(from, "machine", e.getItem());
        }
        capture(e.getDestination());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void pickedUp(InventoryPickupItemEvent e) { capture(e.getInventory()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void burned(FurnaceBurnEvent e) { capture(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void smelted(FurnaceSmeltEvent e) { capture(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void brewed(BrewEvent e) { capture(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void fueled(BrewingStandFuelEvent e) { capture(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void dispensed(BlockDispenseEvent e) { capture(e.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void crafted(CrafterCraftEvent e) { capture(e.getBlock()); }

    private void capture(Inventory inv) {
        Block b = block(inv);
        if (b != null) capture(b);
    }

    private void capture(Block b) {
        captured++;
        plugin.containers().capture(b, "machine");
    }

    private static Block block(Inventory inv) {
        if (inv == null) return null;
        if (inv.getHolder(false) instanceof BlockInventoryHolder h) return h.getBlock();
        if (inv.getHolder(false) instanceof org.bukkit.block.DoubleChest d && d.getLeftSide(false) instanceof BlockInventoryHolder h)
            return h.getBlock();
        return null;
    }

    String status() {
        return "Machines: " + cancelled + " cancelled here (another home runs them), " + captured + " container changes shared";
    }
}
