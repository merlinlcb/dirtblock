package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.BlockChange;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.Stamp;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInteractEvent;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Block data a player changes without changing the block itself: a spawn egg on a spawner, a
 * beacon's effects, a lectern's page, a name or lock. Its data is read before a right-click and
 * when a block's screen opens, and again the tick after (or when the screen closes); if it
 * changed, it goes out as a block change whose old and new state are the same, carrying the data.
 * Placing and breaking such a block need nothing here: LocalWatcher sends the data with the block.
 */
final class SharedTiles implements Listener {
    private final DirtblockPlugin plugin;
    private final Map<UUID, Map.Entry<Block, String>> open = new HashMap<>();
    long sent;

    SharedTiles(DirtblockPlugin plugin) { this.plugin = plugin; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        if (e.useInteractedBlock() == Event.Result.DENY && e.useItemInHand() == Event.Result.DENY) return;
        Block b = e.getClickedBlock();
        if (!TileData.shares(b.getState(false))) return;
        String was = TileData.steady(b);
        if (was == null) return;
        UUID who = e.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> {
            String now = TileData.steady(b);
            if (now != null && !now.equals(was)) send(b, who);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent e) {
        Location at = e.getInventory().getLocation();
        if (at == null) return;
        Block b = at.getBlock();
        if (!TileData.shares(b.getState(false))) return;
        String was = TileData.steady(b);
        if (was != null) open.put(e.getPlayer().getUniqueId(), Map.entry(b, was));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent e) {
        Map.Entry<Block, String> o = open.remove(e.getPlayer().getUniqueId());
        if (o == null) return;
        UUID who = e.getPlayer().getUniqueId();
        // A beacon's payment is used up after the screen closes: look a tick later.
        Bukkit.getScheduler().runTask(plugin, () -> {
            String now = TileData.steady(o.getKey());
            if (now != null && !now.equals(o.getValue())) send(o.getKey(), who);
        });
    }

    /** Share this block's data as it is now. */
    void send(Block b, UUID who) {
        String data = TileData.read(b);
        if (data == null) return;
        String state = b.getBlockData().getAsString();
        BlockChange bc = BlockChange.newBuilder()
                .setDimension(Ids.dimension(b.getWorld()))
                .setX(b.getX()).setY(b.getY()).setZ(b.getZ())
                .setOldState(state).setNewState(state).setBlockData(data).build();
        Stamp stamp = plugin.hlc().now();
        plugin.stamps().put(b, new BlockStamps.Rec(stamp, null, List.of()));
        Change.Builder c = Change.newBuilder().setStamp(stamp).setBlock(bc);
        if (who != null) c.setPlayerId(Ids.bytes(who));
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
        sent++;
        if (plugin.debug) plugin.getLogger().info("sending data " + b.getX() + " " + b.getY() + " " + b.getZ() + " " + data);
    }
}
