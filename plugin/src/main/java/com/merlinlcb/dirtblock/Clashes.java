package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.merlinlcb.dirtblock.proto.BlockChange;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Stamp;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Block changes from other homes, and what happens when two homes changed the same block without
 * seeing each other's change. Every home applies the same rules to the same stamps, so all of them
 * reach the same world without talking it over:
 * <ul>
 * <li>The later change stays (by stamp: time, then counter, then home id). An older change that
 * arrives late is not applied.</li>
 * <li>Both versions go in {@code clashes.log}; {@code /dirtblock restore} puts either one back.</li>
 * <li>A player here whose placed block lost gets it back.</li>
 * <li>Two homes broke the same block: the earlier break's drop counts and the later one's is
 * removed, unless someone already picked it up (then both keep it, and it is logged).</li>
 * <li>A change that took a week or more to arrive (a long split) is flagged for the hosts to vote
 * on. Until host votes exist, the later change stays meanwhile and a host can restore.</li>
 * </ul>
 */
final class Clashes implements Listener {
    static final long LONG_SPLIT_MS = 7L * 24 * 3600 * 1000;

    private final DirtblockPlugin plugin;
    private final Path logFile;
    private final Path refundFile;
    private int nextId = 1;

    Clashes(DirtblockPlugin plugin, Path dir) {
        this.plugin = plugin;
        this.logFile = dir.resolve("clashes.log");
        this.refundFile = dir.resolve("refunds.txt");
        try {
            if (Files.exists(logFile)) nextId = (int) Files.lines(logFile).count() + 1;
        } catch (IOException e) {
            plugin.getLogger().warning("Could not read " + logFile + ": " + e);
        }
    }

    private static boolean isAir(String state) {
        return state.startsWith("minecraft:air") || state.startsWith("minecraft:cave_air")
                || state.startsWith("minecraft:void_air");
    }

    private static String fmt(Stamp s) {
        return s.getTimeMs() + "." + s.getCounter() + "@" + s.getHomeId();
    }

    /** A block change from another home. */
    void apply(Change c) {
        BlockChange bc = c.getBlock();
        World w = Ids.world(bc.getDimension());
        if (w == null) {
            plugin.getLogger().warning("Block change for unknown world " + bc.getDimension());
            return;
        }
        Block b = w.getBlockAt(bc.getX(), bc.getY(), bc.getZ());
        Stamp rs = c.getStamp();
        BlockStamps.Rec cur = plugin.stamps().get(b);
        String now = b.getBlockData().getAsString();
        // Changes from one home are made in order, each knowing the last; only different homes clash.
        boolean otherHome = cur != null && !cur.stamp().getHomeId().equals(rs.getHomeId());
        boolean late = System.currentTimeMillis() - rs.getTimeMs() >= LONG_SPLIT_MS;
        boolean bothBroke = otherHome && isAir(now) && isAir(bc.getNewState()) && !isAir(bc.getOldState());
        List<UUID> theirDrops = new ArrayList<>();
        for (ByteString d : bc.getDropsList()) theirDrops.add(Ids.uuid(d));

        if (cur == null || Hlc.ORDER.compare(rs, cur.stamp()) > 0) {
            // Later: it stays. A clash if whoever made it never saw what is here now.
            if (otherHome && !now.equals(bc.getOldState())) {
                if (!now.equals(bc.getNewState())) {
                    record(b, bc.getNewState(), rs, now, cur.stamp(), late);
                    if (cur.player() != null && !isAir(now)) refund(cur.player(), now, b);
                }
                if (bothBroke) discard(theirDrops, b); // the later break's drop is the extra one
            }
            SharedContainers.setQuietly(b, Bukkit.createBlockData(bc.getNewState()));
            plugin.stamps().put(b, new BlockStamps.Rec(rs, null, theirDrops));
            if (!bc.getBlockEntity().isEmpty()) {
                org.bukkit.inventory.Inventory inv = SharedContainers.inventory(b);
                if (inv != null) {
                    ItemStack[] items = ItemStack.deserializeItemsFromBytes(bc.getBlockEntity().toByteArray());
                    inv.setContents(java.util.Arrays.copyOf(items, inv.getSize()));
                    plugin.containers().stamps().put(b, new BlockStamps.Rec(rs, null, List.of()));
                }
            }
            if (plugin.debug) plugin.getLogger().info("applied " + b.getX() + " " + b.getY() + " " + b.getZ() + " " + bc.getNewState());
        } else {
            // Older than what is here: it does not apply.
            if (otherHome && !now.equals(bc.getNewState())) record(b, now, cur.stamp(), bc.getNewState(), rs, late);
            if (bothBroke) discard(cur.drops(), b); // this home's later break dropped the extra one
            if (plugin.debug) plugin.getLogger().info("kept " + b.getX() + " " + b.getY() + " " + b.getZ() + " " + now + " over older " + bc.getNewState());
        }
    }

    private void record(Block b, String kept, Stamp keptStamp, String lost, Stamp lostStamp, boolean late) {
        int id = nextId++;
        String line = String.join("\t", Integer.toString(id), Long.toString(System.currentTimeMillis()),
                Ids.dimension(b.getWorld()), Integer.toString(b.getX()), Integer.toString(b.getY()), Integer.toString(b.getZ()),
                kept, fmt(keptStamp), lost, fmt(lostStamp), late ? "vote" : "") + "\n";
        try {
            Files.writeString(logFile, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not write " + logFile + ": " + e);
        }
        String where = b.getX() + " " + b.getY() + " " + b.getZ();
        plugin.getLogger().info("Clash #" + id + " at " + where + ": kept " + kept + ", saved " + lost);
        if (late) {
            Component msg = Component.text("[Dirtblock] Both sides of a long split changed " + where
                    + ". The later change stays for now; hosts can put the other back with /dirtblock restore " + id + " lost");
            for (Player p : Bukkit.getOnlinePlayers()) if (p.isOp()) p.sendMessage(msg);
        }
    }

    /** Give a player here back the block they placed that lost. Kept for later if they are offline. */
    private void refund(UUID player, String state, Block where) {
        Material m = Bukkit.createBlockData(state).getPlacementMaterial();
        if (m == Material.AIR || !m.isItem()) return;
        Player p = Bukkit.getPlayer(player);
        if (p != null) {
            give(p, new ItemStack(m));
            p.sendMessage(Component.text("[Dirtblock] Someone at another home changed the block you placed at "
                    + where.getX() + " " + where.getY() + " " + where.getZ() + " later, so you got your "
                    + m.getKey().getKey().replace('_', ' ') + " back."));
        } else {
            try {
                Files.writeString(refundFile, player + " " + m.getKey() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                plugin.getLogger().warning("Could not save a refund for " + player + ": " + e);
            }
        }
    }

    private static void give(Player p, ItemStack item) {
        for (ItemStack left : p.getInventory().addItem(item).values()) p.getWorld().dropItem(p.getLocation(), left);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        if (!Files.exists(refundFile)) return;
        try {
            List<String> keep = new ArrayList<>();
            int n = 0;
            for (String line : Files.readAllLines(refundFile)) {
                String[] f = line.split(" ");
                if (f.length == 2 && f[0].equals(e.getPlayer().getUniqueId().toString())) {
                    Material m = Material.matchMaterial(f[1]);
                    if (m != null) give(e.getPlayer(), new ItemStack(m));
                    n++;
                } else if (!line.isBlank()) {
                    keep.add(line);
                }
            }
            if (n == 0) return;
            Files.write(refundFile, keep);
            e.getPlayer().sendMessage(Component.text("[Dirtblock] You got back " + n
                    + " block(s) you placed that another home changed while you were away."));
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not read " + refundFile + ": " + ex);
        }
    }

    private void discard(List<UUID> drops, Block b) {
        for (UUID id : drops) {
            if (id == null) continue;
            if (plugin.items().discard(id)) {
                if (plugin.debug) plugin.getLogger().info("Removed duplicate drop " + id + " from " + b.getX() + " " + b.getY() + " " + b.getZ());
            } else {
                // Picked up at another home: that home takes it back or logs it.
                if (plugin.debug) plugin.getLogger().info("Duplicate drop " + id + " was picked up at another home");
            }
        }
    }

    // ---- hosts ---------------------------------------------------------------------------

    /** The last few clashes, newest last. */
    List<String> recent(int n) {
        try {
            if (!Files.exists(logFile)) return List.of();
            List<String> all = Files.readAllLines(logFile);
            List<String> out = new ArrayList<>();
            for (String line : all.subList(Math.max(0, all.size() - n), all.size())) {
                String[] f = line.split("\t", -1);
                if (f.length < 11) continue;
                out.add("#" + f[0] + " " + f[3] + " " + f[4] + " " + f[5] + ": kept " + f[6] + ", lost " + f[8]
                        + (f[10].isEmpty() ? "" : " (long split: hosts to vote)"));
            }
            return out;
        } catch (IOException e) {
            return List.of("Could not read " + logFile + ": " + e);
        }
    }

    /** Put back either version of a clash, as a new change made here, so every home gets it. */
    String restore(int id, boolean lost) {
        try {
            if (!Files.exists(logFile)) return "No clashes yet.";
            for (String line : Files.readAllLines(logFile)) {
                String[] f = line.split("\t", -1);
                if (f.length < 11 || !f[0].equals(Integer.toString(id))) continue;
                World w = Ids.world(f[2]);
                if (w == null) return "Unknown world " + f[2];
                Block b = w.getBlockAt(Integer.parseInt(f[3]), Integer.parseInt(f[4]), Integer.parseInt(f[5]));
                String state = lost ? f[8] : f[6];
                BlockData data = Bukkit.createBlockData(state);
                plugin.watcher().touch(b, null);
                SharedContainers.setQuietly(b, data);
                return "Restored " + b.getX() + " " + b.getY() + " " + b.getZ() + " to " + state;
            }
            return "No clash #" + id;
        } catch (IOException | RuntimeException e) {
            return "Could not restore: " + e;
        }
    }
}
