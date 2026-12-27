package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.merlinlcb.dirtblock.proto.BlockChange;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.ClashProposal;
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
 * <li>A clash where the older change is a week or more old (both sides of a long split changed the
 * block) is flagged for the hosts to vote on. The later change stays meanwhile; {@code /dirtblock
 * restore N lost} proposes putting the other back, and once a majority of hosts vote yes the home
 * that proposed it puts it back, if nothing has changed the block since.</li>
 * </ul>
 */
final class Clashes implements Listener {
    static final long LONG_SPLIT_MS = 7L * 24 * 3600 * 1000;

    /** How old the older change of a clash must be for the hosts to vote (hidden setting long-split-seconds, for tests). */
    private final long longSplitMs;
    private final long backupDelayTicks;

    private final DirtblockPlugin plugin;
    private final Path logFile;
    private final Path refundFile;
    /** The latest record at each block that has clashed, by "dim x y z": updated in place as the rest of a split arrives. */
    private final java.util.Map<String, String[]> latest = new java.util.HashMap<>();

    Clashes(DirtblockPlugin plugin, Path dir) {
        this.plugin = plugin;
        this.logFile = dir.resolve("clashes.log");
        this.refundFile = dir.resolve("refunds.txt");
        this.longSplitMs = plugin.getConfig().getLong("long-split-seconds", LONG_SPLIT_MS / 1000) * 1000;
        this.backupDelayTicks = plugin.getConfig().getLong("clash-backup-seconds", 30) * 20;
        try {
            if (Files.exists(logFile)) for (String line : Files.readAllLines(logFile)) {
                String[] f = line.split("\t", -1);
                if (f.length >= 11) latest.put(f[2] + " " + f[3] + " " + f[4] + " " + f[5], f);
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Could not read " + logFile + ": " + e);
        }
    }

    private static String pos(Block b) {
        return Ids.dimension(b.getWorld()) + " " + b.getX() + " " + b.getY() + " " + b.getZ();
    }

    private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";

    /**
     * A clash's name, the same at every home: from the block and the two changes. Each home sees the
     * other side's changes arrive one by one and updates its record as they do, so once the split is
     * over every home holds the same record under the same name.
     */
    static String clashId(String pos, Stamp kept, Stamp lost) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((pos + "|" + fmt(kept) + "|" + fmt(lost)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            long v = 0;
            for (int i = 0; i < 5; i++) v = (v << 8) | (h[i] & 0xff);
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 7; i++) out.append(ALPHABET.charAt((int) ((v >> (35 - 5 * (i + 1))) & 31)));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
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
        // Judged by the older of the two changes, so every home flags the same clashes.
        boolean late = cur != null && System.currentTimeMillis() - Math.min(rs.getTimeMs(), cur.stamp().getTimeMs()) >= longSplitMs;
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
            } else if (cur != null && !otherHome) {
                // A later change from the side that won a clash here: the record follows it.
                String[] f = latest.get(pos(b));
                if (f != null && f[7].equals(fmt(cur.stamp())))
                    update(b, f, bc.getNewState(), rs, f[8], parseStamp(f[9]), !f[10].isEmpty());
            }
            org.bukkit.block.data.BlockData want = Bukkit.createBlockData(bc.getNewState());
            boolean physics = (SharedContainers.redstone(want) || SharedContainers.redstone(b.getBlockData()))
                    && plugin.runners().runsHere(b);
            SharedContainers.setQuietly(b, want, physics);
            plugin.stamps().put(b, new BlockStamps.Rec(rs, null, theirDrops));
            if (!bc.getBlockEntity().isEmpty()) {
                org.bukkit.inventory.Inventory inv = SharedContainers.inventory(b);
                if (inv != null) {
                    ItemStack[] items = ItemStack.deserializeItemsFromBytes(bc.getBlockEntity().toByteArray());
                    inv.setContents(java.util.Arrays.copyOf(items, inv.getSize()));
                    plugin.containers().stamps().put(b, new BlockStamps.Rec(rs, null, List.of()));
                }
            }
            if (!bc.getBlockData().isEmpty() && !TileData.write(b, bc.getBlockData()))
                plugin.getLogger().warning("Could not write block data at " + b.getX() + " " + b.getY() + " " + b.getZ());
            if (plugin.debug) plugin.getLogger().info("applied " + b.getX() + " " + b.getY() + " " + b.getZ() + " " + bc.getNewState());
        } else {
            // Older than what is here: it does not apply.
            if (otherHome && !now.equals(bc.getNewState())) record(b, now, cur.stamp(), bc.getNewState(), rs, late);
            if (bothBroke) discard(cur.drops(), b); // this home's later break dropped the extra one
            if (plugin.debug) plugin.getLogger().info("kept " + b.getX() + " " + b.getY() + " " + b.getZ() + " " + now + " over older " + bc.getNewState());
        }
    }

    private void record(Block b, String kept, Stamp keptStamp, String lost, Stamp lostStamp, boolean late) {
        // The same clash again, one more change of the other side later: update it, not a second record.
        String[] f = latest.get(pos(b));
        if (f != null && (f[7].equals(fmt(keptStamp)) || f[9].equals(fmt(lostStamp)))) {
            update(b, f, kept, keptStamp, lost, lostStamp, late || !f[10].isEmpty());
            return;
        }
        String id = clashId(pos(b), keptStamp, lostStamp);
        String[] rec = fields(id, b, kept, keptStamp, lost, lostStamp, late);
        try {
            Files.writeString(logFile, String.join("\t", rec) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not write " + logFile + ": " + e);
        }
        latest.put(pos(b), rec);
        String where = b.getX() + " " + b.getY() + " " + b.getZ();
        plugin.getLogger().info("Clash #" + id + " at " + where + ": kept " + kept + ", saved " + lost);
        if (late) tellOps(id, where, kept, lost);
    }

    private static String[] fields(String id, Block b, String kept, Stamp keptStamp, String lost, Stamp lostStamp, boolean late) {
        return new String[]{id, Long.toString(System.currentTimeMillis()), Ids.dimension(b.getWorld()),
                Integer.toString(b.getX()), Integer.toString(b.getY()), Integer.toString(b.getZ()),
                kept, fmt(keptStamp), lost, fmt(lostStamp), late ? "vote" : ""};
    }

    /** Rewrite one record in clashes.log under its new name. */
    private void update(Block b, String[] old, String kept, Stamp keptStamp, String lost, Stamp lostStamp, boolean late) {
        String id = clashId(pos(b), keptStamp, lostStamp);
        String[] rec = fields(id, b, kept, keptStamp, lost, lostStamp, late);
        rec[1] = old[1];
        try {
            List<String> all = new ArrayList<>(Files.readAllLines(logFile));
            for (int i = all.size() - 1; i >= 0; i--) {
                if (all.get(i).startsWith(old[0] + "\t")) {
                    all.set(i, String.join("\t", rec));
                    break;
                }
            }
            Files.write(logFile, all);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not write " + logFile + ": " + e);
        }
        latest.put(pos(b), rec);
        String where = b.getX() + " " + b.getY() + " " + b.getZ();
        if (!id.equals(old[0]))
            plugin.getLogger().info("Clash #" + id + " at " + where + ": kept " + kept + ", saved " + lost + " (was #" + old[0] + ")");
        if (late && old[10].isEmpty()) tellOps(id, where, kept, lost);
    }

    private static void tellOps(String id, String where, String kept, String lost) {
        Component msg = Component.text("[Dirtblock] Both sides of a long split changed " + where
                + " (kept " + kept + ", lost " + lost + "). The later change stays; to propose putting the other back for the hosts to vote on: /dirtblock restore " + id + " lost");
        for (Player p : Bukkit.getOnlinePlayers()) if (p.isOp()) p.sendMessage(msg);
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

    private String[] find(String id) throws IOException {
        if (!Files.exists(logFile)) return null;
        String want = id.startsWith("#") ? id.substring(1) : id;
        for (String line : Files.readAllLines(logFile)) {
            String[] f = line.split("\t", -1);
            if (f.length >= 11 && f[0].equalsIgnoreCase(want)) return f;
        }
        return null;
    }

    private static Stamp parseStamp(String s) {
        int dot = s.indexOf('.'), at = s.indexOf('@');
        return Stamp.newBuilder().setTimeMs(Long.parseLong(s.substring(0, dot)))
                .setCounter(Integer.parseInt(s.substring(dot + 1, at))).setHomeId(s.substring(at + 1)).build();
    }

    /** For a long-split clash: the proposal to put the losing version back, for the hosts to vote on; else null. */
    ClashProposal proposal(String id) {
        try {
            String[] f = find(id);
            if (f == null || !f[10].equals("vote")) return null;
            return ClashProposal.newBuilder().setDimension(f[2]).setX(Integer.parseInt(f[3])).setY(Integer.parseInt(f[4]))
                    .setZ(Integer.parseInt(f[5])).setStandingState(f[6]).setStanding(parseStamp(f[7])).setRestoreState(f[8]).build();
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("Could not read clash #" + id + ": " + e);
            return null;
        }
    }

    /**
     * The hosts approved putting a block back. The home that proposed it makes the change (the others
     * get it from there), and only while the block is still what was voted on.
     */
    /**
     * The hosts voted to put a long-split clash back. The proposing home does it at once; any other
     * home does it 30 seconds later if it still has not happened (the proposer may never come back).
     * Two homes doing it is harmless: both put back the same block, which is no clash.
     */
    void approved(ClashProposal p) {
        if (p.getProposedBy().equals(plugin.protect().selfHome())) putBack(p);
        else Bukkit.getScheduler().runTaskLater(plugin, () -> putBack(p), backupDelayTicks);
    }

    private void putBack(ClashProposal p) {
        World w = Ids.world(p.getDimension());
        if (w == null) return;
        Block b = w.getBlockAt(p.getX(), p.getY(), p.getZ());
        BlockStamps.Rec cur = plugin.stamps().get(b);
        if (cur == null || Hlc.ORDER.compare(cur.stamp(), p.getStanding()) != 0) return; // done already, or changed since
        plugin.watcher().touch(b, null);
        SharedContainers.setQuietly(b, Bukkit.createBlockData(p.getRestoreState()));
        String msg = "The hosts voted to put back " + p.getRestoreState() + " at " + p.getX() + " " + p.getY() + " " + p.getZ()
                + " (proposed by " + p.getPlayerName() + (p.getProposedBy().equals(plugin.protect().selfHome()) ? "" : " at " + p.getProposedBy()) + "); done.";
        plugin.getLogger().info(msg);
        Component c = Component.text("[Dirtblock] " + msg);
        for (Player op : Bukkit.getOnlinePlayers()) if (op.isOp()) op.sendMessage(c);
    }

    /** Put back either version of a clash, as a new change made here, so every home gets it. */
    String restore(String id, boolean lost) {
        try {
            String[] f = find(id);
            if (f == null) return "No clash #" + id;
            {
                World w = Ids.world(f[2]);
                if (w == null) return "Unknown world " + f[2];
                Block b = w.getBlockAt(Integer.parseInt(f[3]), Integer.parseInt(f[4]), Integer.parseInt(f[5]));
                String state = lost ? f[8] : f[6];
                BlockData data = Bukkit.createBlockData(state);
                plugin.watcher().touch(b, null);
                SharedContainers.setQuietly(b, data);
                return "Restored " + b.getX() + " " + b.getY() + " " + b.getZ() + " to " + state;
            }
        } catch (IOException | RuntimeException e) {
            return "Could not restore: " + e;
        }
    }
}
