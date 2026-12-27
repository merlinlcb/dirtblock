package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.ContainerChange;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.SlotChange;
import com.merlinlcb.dirtblock.proto.Stamp;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Chests, barrels, furnaces and every other block that holds items. When a player here changes
 * one, the slots that changed go to the other homes as a difference (what was in the slot, what is
 * in it now). Another home applies it as "take this many out, put this many in", not "make it
 * look like this", so two players using the same chest at two homes both get their way.
 * <p>
 * The one thing that cannot both happen is two players taking the same items. Then the home whose
 * take came later (by stamp) removes the copy from its taker if they still have it; if they don't,
 * both keep it and the duplicate is logged ({@link Dupes}). Both homes see the same two stamps, so
 * exactly one of them acts.
 * <p>
 * Hoppers, furnaces and other machines run only at the chunk's runner ({@link Machines}); what
 * they move is sent like a player's change, with taker "machine". Chunk checks compare container
 * contents and mend any that drifted.
 */
final class SharedContainers implements Listener {
    /** How long this home remembers its own takes, to settle clashes with changes that arrive late. */
    private static final long MEMORY_MS = 30 * 60_000;

    record Key(World world, int x, int y, int z) {
        static Key of(Block b) { return new Key(b.getWorld(), b.getX(), b.getY(), b.getZ()); }
        Block block() { return world.getBlockAt(x, y, z); }
    }

    /** Count of one kind of item. */
    static final class Kind {
        final ItemStack one;
        int n;
        int settled; // of a take or put here: how much a clash has already dealt with
        Kind(ItemStack one, int n) { this.one = one; this.n = n; }
    }

    /** A change made here: when, where the items went or came from, and the count of each kind (out < 0). */
    private record Op(Stamp stamp, String taker, List<Kind> net, long at) {}

    /** fixSlot/fixAmount: see {@link #capture(Block, String, ItemStack)}. */
    private record Pending(Block block, ItemStack[] before, String taker, int fixSlot, int fixAmount) {}

    private final DirtblockPlugin plugin;
    private final BlockStamps stamps;
    private final Dupes dupes;
    private final Map<Key, Pending> pending = new LinkedHashMap<>();
    /** Machine moves held back to go out together, once a second: a hopper chain is not one change per item. */
    private final Map<Key, Pending> batch = new LinkedHashMap<>();
    private int batchTask = -1;
    long batched;
    private final Map<Key, ArrayDeque<Op>> ops = new HashMap<>();
    private boolean flushScheduled;
    long sent, applied, shortfalls, overflows;

    SharedContainers(DirtblockPlugin plugin, BlockStamps stamps, Dupes dupes) {
        this.plugin = plugin;
        this.stamps = stamps;
        this.dupes = dupes;
    }

    // ---- the record of recent takes, kept on disk so a crash does not lose it ---------------

    private Journal journal;

    /** Read back the takes of the last half hour (after a crash, the ones a clash may still need). */
    void loadTakes(java.nio.file.Path file) {
        journal = new Journal(file, plugin.getLogger());
        long cutoff = System.currentTimeMillis() - MEMORY_MS;
        Map<String, Op> byStamp = new HashMap<>();
        int bad = 0;
        for (String[] f : journal.load()) {
            try {
                if (f[0].equals("o") && f.length >= 9) {
                    long at = Long.parseLong(f[7]);
                    World w = Ids.world(f[1]);
                    if (at < cutoff || w == null) continue;
                    List<Kind> net = new ArrayList<>();
                    for (String k : f[8].split(",")) {
                        String[] kp = k.split(":");
                        Kind kind = new Kind(ItemStack.deserializeBytes(Journal.unb64(kp[0])), Integer.parseInt(kp[1]));
                        kind.settled = Integer.parseInt(kp[2]);
                        net.add(kind);
                    }
                    Op op = new Op(Journal.stamp(f[5]), f[6], net, at);
                    ops.computeIfAbsent(new Key(w, Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])), x -> new ArrayDeque<>()).addFirst(op);
                    byStamp.put(f[5], op);
                } else if (f[0].equals("s") && f.length >= 4) {
                    Op op = byStamp.get(f[1]);
                    if (op != null) op.net.get(Integer.parseInt(f[2])).settled = Integer.parseInt(f[3]);
                }
            } catch (RuntimeException e) {
                bad++;
            }
        }
        if (bad > 0) plugin.getLogger().warning("Skipped " + bad + " unreadable line(s) in " + file);
        compactTakes();
    }

    private static String[] opLine(Key k, Op op) {
        StringBuilder kinds = new StringBuilder();
        for (Kind x : op.net) {
            if (kinds.length() > 0) kinds.append(',');
            kinds.append(Journal.b64(x.one.serializeAsBytes())).append(':').append(x.n).append(':').append(x.settled);
        }
        return new String[]{"o", Ids.dimension(k.world()), Integer.toString(k.x()), Integer.toString(k.y()), Integer.toString(k.z()),
                Journal.fmt(op.stamp), op.taker, Long.toString(op.at), kinds.toString()};
    }

    /** A clash dealt with part of a take: note it, so a restart does not deal with it again. */
    private void settled(Op op, Kind k) {
        if (journal != null) journal.add("s", Journal.fmt(op.stamp), Integer.toString(op.net.indexOf(k)), Integer.toString(k.settled));
    }

    /** Rewrite the file as what is in memory now (oldest first). */
    private void compactTakes() {
        if (journal == null) return;
        List<String> lines = new ArrayList<>();
        for (Map.Entry<Key, ArrayDeque<Op>> e : ops.entrySet()) {
            Iterator<Op> it = e.getValue().descendingIterator();
            while (it.hasNext()) lines.add(String.join("\t", opLine(e.getKey(), it.next())));
        }
        journal.rewrite(lines);
    }

    /** Once a second. */
    void flushTakes() {
        if (journal != null) journal.flush();
    }

    BlockStamps stamps() { return stamps; }

    // ---- what each container already holds ------------------------------------------------
    //
    // The world files are saved bit by bit (chunks unload, autosaves are written in the
    // background), so after a crash a container can hold changes newer or older than this home's
    // record of what it applied. Each container therefore carries, in its own saved data, the
    // newest stamp from each home it holds: a change that arrives again is skipped, one that never
    // reached the disk is made.

    private org.bukkit.NamespacedKey seenKey() { return new org.bukkit.NamespacedKey(plugin, "seen"); }

    private org.bukkit.persistence.PersistentDataContainer pdc(Block b) {
        return b.getState(false) instanceof org.bukkit.block.TileState t ? t.getPersistentDataContainer() : null;
    }

    /** The raw record: "home=time:counter,..." or "". */
    String seenRaw(Block b) {
        var d = pdc(b);
        String s = d == null ? null : d.get(seenKey(), org.bukkit.persistence.PersistentDataType.STRING);
        return s == null ? "" : s;
    }

    void setSeenRaw(Block b, String raw) {
        var d = pdc(b);
        if (d == null) return;
        if (raw.isEmpty()) d.remove(seenKey());
        else d.set(seenKey(), org.bukkit.persistence.PersistentDataType.STRING, raw);
    }

    static Map<String, long[]> parseSeen(String raw) {
        Map<String, long[]> m = new java.util.TreeMap<>();
        if (raw.isEmpty()) return m;
        for (String part : raw.split(",")) {
            int eq = part.indexOf('='), colon = part.lastIndexOf(':');
            if (eq < 0 || colon < eq) continue;
            try {
                m.put(part.substring(0, eq), new long[]{Long.parseLong(part.substring(eq + 1, colon)), Long.parseLong(part.substring(colon + 1))});
            } catch (NumberFormatException ignored) {}
        }
        return m;
    }

    /** Does this container already hold the change with this stamp? */
    boolean holds(Block b, Stamp s) {
        long[] have = parseSeen(seenRaw(b)).get(s.getHomeId());
        if (have == null) {
            // Nothing from that home yet: a change stamped before this block was placed was for
            // an earlier container here, which is gone.
            BlockStamps.Rec placed = plugin.stamps().get(b);
            return placed != null && Hlc.ORDER.compare(s, placed.stamp()) < 0;
        }
        return have[0] > s.getTimeMs() || (have[0] == s.getTimeMs() && have[1] >= s.getCounter());
    }

    void markHeld(Block b, Stamp s) {
        Map<String, long[]> m = parseSeen(seenRaw(b));
        long[] have = m.get(s.getHomeId());
        if (have != null && (have[0] > s.getTimeMs() || (have[0] == s.getTimeMs() && have[1] >= s.getCounter()))) return;
        m.put(s.getHomeId(), new long[]{s.getTimeMs(), s.getCounter()});
        StringBuilder out = new StringBuilder();
        m.forEach((h, v) -> out.append(out.isEmpty() ? "" : ",").append(h).append('=').append(v[0]).append(':').append(v[1]));
        setSeenRaw(b, out.toString());
    }

    long repeats;

    // ---- items ---------------------------------------------------------------------------

    static boolean empty(ItemStack s) {
        return s == null || s.isEmpty();
    }

    static ItemStack item(ByteString b) {
        if (b.isEmpty()) return null;
        ItemStack s = ItemStack.deserializeBytes(b.toByteArray());
        return s.isEmpty() ? null : s;
    }

    static ByteString bytes(ItemStack s) {
        return empty(s) ? ByteString.EMPTY : ByteString.copyFrom(s.serializeAsBytes());
    }

    static boolean same(ItemStack a, ItemStack b) {
        if (empty(a) || empty(b)) return empty(a) == empty(b);
        return a.equals(b);
    }

    static String name(ItemStack s) {
        return s.getType().getKey().getKey();
    }

    static String where(Block b) {
        return Ids.dimension(b.getWorld()) + " " + b.getX() + " " + b.getY() + " " + b.getZ();
    }

    /** The items of the container at this block (one half of a double chest), or null. */
    static Inventory inventory(Block b) {
        BlockState st = b.getState(false);
        if (st instanceof Chest ch) return ch.getBlockInventory();
        if (st instanceof Container c) return c.getInventory();
        return null;
    }

    /** The container blocks behind an open inventory: none for a player's own or an ender chest. */
    static List<Block> blocks(Inventory inv) {
        if (inv == null) return List.of();
        InventoryHolder h = inv.getHolder(false);
        if (h instanceof DoubleChest dc) {
            List<Block> out = new ArrayList<>(2);
            if (dc.getLeftSide() instanceof BlockState l) out.add(l.getBlock());
            if (dc.getRightSide() instanceof BlockState r) out.add(r.getBlock());
            return out;
        }
        if (h instanceof BlockState bs && inventory(bs.getBlock()) != null) return List.of(bs.getBlock());
        return List.of();
    }

    static List<Kind> net(List<SlotChange> slots) {
        List<Kind> out = new ArrayList<>();
        for (SlotChange sc : slots) {
            add(out, item(sc.getOldItem()), -1);
            add(out, item(sc.getNewItem()), 1);
        }
        out.removeIf(k -> k.n == 0);
        return out;
    }

    private static void add(List<Kind> list, ItemStack s, int sign) {
        if (empty(s)) return;
        for (Kind k : list) {
            if (k.one.isSimilar(s)) {
                k.n += sign * s.getAmount();
                return;
            }
        }
        list.add(new Kind(s.asOne(), sign * s.getAmount()));
    }

    // ---- changes made here -----------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        capture(e.getView().getTopInventory(), e.getWhoClicked());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent e) {
        capture(e.getView().getTopInventory(), e.getWhoClicked());
    }

    private void capture(Inventory top, HumanEntity who) {
        for (Block b : blocks(top)) capture(b, "player:" + who.getUniqueId());
    }

    /**
     * About to change this container (events fire before the change): note what it holds now.
     * The difference is sent at the start of the next tick, before hoppers and furnaces run.
     */
    void capture(Block b, String taker) { capture(b, taker, null); }

    /**
     * As above, for the source of an item move. While a hopper's move event runs, Paper shrinks
     * the source stack to the amount being moved and grows it back afterwards, so the slot reads
     * wrong now: remember it and work out its real "before" at flush, from what is left plus the
     * amount moved. A hopper takes from the first slot it can, so that is the first slot holding
     * just the moved amount.
     */
    void capture(Block b, String taker, ItemStack moved) {
        Key k = Key.of(b);
        if (batch.containsKey(k)) {
            // Its "before" is already noted, from the first machine move this second.
            if (taker.equals("machine")) return;
            sendBatch(); // someone else changes it: what the machines did goes first
        }
        if (!pending.containsKey(k)) {
            Inventory inv = inventory(b);
            if (inv == null) return;
            ItemStack[] before = inv.getContents();
            int fix = -1;
            for (int i = 0; i < before.length; i++) {
                if (before[i] == null) continue;
                before[i] = before[i].clone();
                if (fix < 0 && moved != null && before[i].isSimilar(moved)
                        && before[i].getAmount() == moved.getAmount()) fix = i;
            }
            pending.put(k, new Pending(b, before, taker, fix, fix < 0 ? 0 : moved.getAmount()));
        } else if (moved == null && pending.get(k).fixSlot() >= 0) {
            // The source of a move earlier this tick now takes items in (a hopper pushes, then
            // pulls): its slot reads true again, so settle its "before" now. At flush the refilled
            // slot would count the pulled item as never having left.
            Pending p = pending.get(k);
            Inventory inv = inventory(b);
            if (inv != null && p.fixSlot() < inv.getSize()) {
                ItemStack cur = inv.getItem(p.fixSlot());
                int left = cur != null && cur.isSimilar(p.before()[p.fixSlot()]) ? cur.getAmount() : 0;
                p.before()[p.fixSlot()].setAmount(left + p.fixAmount());
            }
            pending.put(k, new Pending(p.block(), p.before(), p.taker(), -1, 0));
        }
        if (!flushScheduled) {
            flushScheduled = true;
            Bukkit.getScheduler().runTask(plugin, this::tickFlush);
        }
    }

    /** Send what changed since capture, as one change: a transfer between two containers stays whole. */
    /**
     * A change made here and not yet sent is measured as "before" against "now": send it before
     * anything else changes this container, or the other change would be sent back as ours.
     */
    void sendPending(Block b) {
        Key k = Key.of(b);
        if (pending.containsKey(k) || batch.containsKey(k)) flush();
    }

    /** Send everything not yet sent, machine moves included (before a save, or when stopping). */
    void flush() {
        flushScheduled = false;
        moveToBatch();
        sendBatch();
    }

    /** The start of the next tick: machine moves wait in the batch, the rest go now. */
    private void tickFlush() {
        flushScheduled = false;
        moveToBatch();
        if (!pending.isEmpty()) {
            sendBatch(); // with them, so a transfer between a machine and a player's chest stays whole
        } else if (!batch.isEmpty() && batchTask < 0) {
            batchTask = Bukkit.getScheduler().runTaskLater(plugin, this::sendBatch, 20).getTaskId();
        }
    }

    /** Machine-only pendings, their "before" settled (the move event is over now), into the batch. */
    private void moveToBatch() {
        if (pending.isEmpty()) return;
        boolean onlyMachines = true;
        for (Pending p : pending.values()) if (!p.taker().equals("machine")) { onlyMachines = false; break; }
        if (!onlyMachines) return;
        for (Map.Entry<Key, Pending> en : pending.entrySet()) {
            Pending p = settle(en.getValue());
            if (batch.putIfAbsent(en.getKey(), p) != null) batched++;
        }
        pending.clear();
    }

    private Pending settle(Pending p) {
        if (p.fixSlot() < 0) return p;
        Inventory inv = inventory(p.block());
        if (inv != null && p.fixSlot() < inv.getSize()) {
            ItemStack cur = inv.getItem(p.fixSlot());
            if (cur != null && cur.isSimilar(p.before()[p.fixSlot()])) p.before()[p.fixSlot()].setAmount(cur.getAmount() + p.fixAmount());
        }
        return new Pending(p.block(), p.before(), p.taker(), -1, 0);
    }

    private void sendBatch() {
        if (batchTask >= 0) { Bukkit.getScheduler().cancelTask(batchTask); batchTask = -1; }
        if (!batch.isEmpty()) {
            // Older than anything in pending: these go first, pending's "before" counts them in.
            Map<Key, Pending> all = new LinkedHashMap<>(batch);
            for (Map.Entry<Key, Pending> en : pending.entrySet()) all.putIfAbsent(en.getKey(), en.getValue());
            batch.clear();
            pending.clear();
            pending.putAll(all);
        }
        send();
    }

    private void send() {
        if (pending.isEmpty()) return;
        List<Pending> list = new ArrayList<>(pending.values());
        pending.clear();
        Stamp stamp = plugin.hlc().now();
        ContainerChange.Builder main = null;
        UUID player = null;
        for (Pending p : list) {
            Inventory inv = inventory(p.block);
            if (inv == null) continue; // broken in the meantime: its contents dropped as items
            ItemStack[] now = inv.getContents();
            if (p.fixSlot >= 0 && p.fixSlot < now.length && now[p.fixSlot] != null
                    && now[p.fixSlot].isSimilar(p.before[p.fixSlot])) {
                p.before[p.fixSlot].setAmount(now[p.fixSlot].getAmount() + p.fixAmount);
            }
            ContainerChange.Builder cc = ContainerChange.newBuilder()
                    .setDimension(Ids.dimension(p.block.getWorld()))
                    .setX(p.block.getX()).setY(p.block.getY()).setZ(p.block.getZ())
                    .setTaker(p.taker);
            int n = Math.min(now.length, p.before.length);
            for (int i = 0; i < n; i++) {
                if (!same(p.before[i], now[i])) {
                    cc.addSlots(SlotChange.newBuilder().setSlot(i)
                            .setOldItem(bytes(p.before[i])).setNewItem(bytes(now[i])));
                }
            }
            if (cc.getSlotsCount() == 0) continue;
            remember(Key.of(p.block), new Op(stamp, p.taker, net(cc.getSlotsList()), System.currentTimeMillis()));
            markHeld(p.block, stamp);
            stamps.put(p.block, new BlockStamps.Rec(stamp, null, List.of()));
            plugin.checker().containerChanged(p.block);
            if (p.taker.startsWith("player:")) player = Ids.parse(p.taker.substring(7));
            if (main == null) main = cc;
            else main.addAlso(cc);
        }
        if (main == null) return;
        Change.Builder c = Change.newBuilder().setStamp(stamp).setContainer(main);
        if (player != null) c.setPlayerId(Ids.bytes(player));
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
        sent++;
        if (player != null) {
            Player p = Bukkit.getPlayer(player);
            if (p != null) plugin.saves().send(p); // their side of the transfer goes out with it
        }
    }

    private void remember(Key k, Op op) {
        ArrayDeque<Op> q = ops.computeIfAbsent(k, x -> new ArrayDeque<>());
        q.addFirst(op);
        if (journal != null && !op.net.isEmpty()) journal.add(opLine(k, op));
        long cutoff = System.currentTimeMillis() - MEMORY_MS;
        while (!q.isEmpty() && q.peekLast().at < cutoff) q.removeLast();
    }

    /** Now and then: forget old takes. */
    void sweep() {
        long cutoff = System.currentTimeMillis() - MEMORY_MS;
        Iterator<ArrayDeque<Op>> it = ops.values().iterator();
        while (it.hasNext()) {
            ArrayDeque<Op> q = it.next();
            while (!q.isEmpty() && q.peekLast().at < cutoff) q.removeLast();
            if (q.isEmpty()) it.remove();
        }
        compactTakes();
    }

    // ---- changes from other homes ----------------------------------------------------------

    void apply(Change c) {
        apply(c.getContainer(), c.getStamp());
        for (ContainerChange also : c.getContainer().getAlsoList()) apply(also, c.getStamp());
        applied++;
    }

    private void apply(ContainerChange cc, Stamp rs) {
        World w = Ids.world(cc.getDimension());
        if (w == null) return;
        Block b = w.getBlockAt(cc.getX(), cc.getY(), cc.getZ());
        Inventory inv = inventory(b);
        if (inv == null) {
            // The container is gone here (broken, and its items dropped). Chunk checks settle the rest.
            plugin.getLogger().info("Container change for " + where(b) + ", which holds no items here");
            return;
        }
        sendPending(b);
        if (holds(b, rs)) { // already in this container's saved contents
            repeats++;
            BlockStamps.Rec placed = plugin.stamps().get(b);
            plugin.getLogger().info("Already held at " + where(b) + ": " + ChunkChecker.fmt(rs) + " (seen " + seenRaw(b)
                    + ", placed " + (placed == null ? "-" : ChunkChecker.fmt(placed.stamp())) + ")");
            return;
        }
        markHeld(b, rs);
        applyUnchecked(cc, rs, b, inv);
    }

    private void applyUnchecked(ContainerChange cc, Stamp rs, Block b, Inventory inv) {
        if (plugin.debug) {
            StringBuilder d = new StringBuilder("container " + where(b) + " by " + cc.getTaker() + ":");
            for (SlotChange sc : cc.getSlotsList()) d.append(" ").append(sc.getSlot()).append("=").append(brief(item(sc.getOldItem())))
                    .append(">").append(brief(item(sc.getNewItem())));
            plugin.getLogger().info(d.toString());
        }
        List<Kind> missing = new ArrayList<>();
        List<Kind> extra = new ArrayList<>();
        // Take out first, so items this change moves inside the container are not taken twice.
        for (SlotChange sc : cc.getSlotsList()) {
            ItemStack old = item(sc.getOldItem()), neu = item(sc.getNewItem());
            int out;
            if (old == null) continue;
            if (neu != null && old.isSimilar(neu)) out = old.getAmount() - neu.getAmount();
            else out = old.getAmount();
            if (out <= 0) continue;
            int got = take(inv, sc.getSlot(), old, out);
            if (got < out) got += takeAnywhere(inv, old, out - got);
            if (got < out) add(missing, old.asQuantity(out - got), 1);
        }
        for (SlotChange sc : cc.getSlotsList()) {
            ItemStack old = item(sc.getOldItem()), neu = item(sc.getNewItem());
            int in;
            if (neu == null) continue;
            if (old != null && old.isSimilar(neu)) in = neu.getAmount() - old.getAmount();
            else in = neu.getAmount();
            if (in <= 0) continue;
            int left = put(inv, sc.getSlot(), neu, in);
            if (left > 0) left = putAnywhere(inv, neu, left);
            if (left > 0) add(extra, neu.asQuantity(left), 1);
        }
        BlockStamps.Rec cur = stamps.get(b);
        if (cur == null || Hlc.ORDER.compare(rs, cur.stamp()) > 0) stamps.put(b, new BlockStamps.Rec(rs, null, List.of()));
        plugin.checker().containerChanged(b);
        if (!missing.isEmpty()) settleMissing(b, rs, missing, cc.getTaker());
        if (!extra.isEmpty()) settleExtra(b, inv, rs, extra, cc.getTaker());
    }

    /**
     * Our own change, lost in a crash: make it again. Slots that already hold the new item are
     * left alone, so a change that did reach the saved world is not made twice.
     */
    void replay(Change c) {
        replay(c.getContainer(), c.getStamp());
        for (ContainerChange also : c.getContainer().getAlsoList()) replay(also, c.getStamp());
    }

    private void replay(ContainerChange cc, Stamp rs) {
        World w = Ids.world(cc.getDimension());
        Block b = w == null ? null : w.getBlockAt(cc.getX(), cc.getY(), cc.getZ());
        Inventory inv = b == null ? null : inventory(b);
        if (inv == null) return;
        sendPending(b);
        if (holds(b, rs)) { // it reached the saved world after all
            repeats++;
            return;
        }
        ContainerChange.Builder rest = cc.toBuilder().clearSlots().clearAlso();
        int done = 0;
        for (SlotChange sc : cc.getSlotsList()) {
            ItemStack cur = sc.getSlot() < inv.getSize() ? inv.getItem(sc.getSlot()) : null;
            if (same(cur, item(sc.getNewItem()))) continue;
            if (same(cur, item(sc.getOldItem()))) {
                inv.setItem(sc.getSlot(), item(sc.getNewItem()));
                done++;
            } else {
                rest.addSlots(sc);
            }
        }
        markHeld(b, rs);
        if (rest.getSlotsCount() > 0) applyUnchecked(rest.build(), rs, b, inv); // the slot moved on: settle by kind
        BlockStamps.Rec cur = stamps.get(b);
        if (cur == null || Hlc.ORDER.compare(rs, cur.stamp()) > 0) stamps.put(b, new BlockStamps.Rec(rs, null, List.of()));
        if (done > 0 || rest.getSlotsCount() > 0) plugin.checker().containerChanged(b);
    }

    private static String brief(ItemStack s) { return s == null ? "-" : s.getType().getKey().getKey() + ":" + s.getAmount(); }

    private static int max(Inventory inv, ItemStack kind) {
        return Math.max(1, Math.min(kind.getMaxStackSize(), inv.getMaxStackSize()));
    }

    private static int take(Inventory inv, int slot, ItemStack kind, int n) {
        if (slot < 0 || slot >= inv.getSize()) return 0;
        ItemStack cur = inv.getItem(slot);
        if (empty(cur) || !cur.isSimilar(kind)) return 0;
        int k = Math.min(n, cur.getAmount());
        int left = cur.getAmount() - k;
        inv.setItem(slot, left == 0 ? null : cur.asQuantity(left));
        return k;
    }

    static int takeAnywhere(Inventory inv, ItemStack kind, int n) {
        int got = 0;
        for (int i = 0; i < inv.getSize() && got < n; i++) got += take(inv, i, kind, n - got);
        return got;
    }

    private static int put(Inventory inv, int slot, ItemStack kind, int n) {
        if (slot < 0 || slot >= inv.getSize()) return n;
        ItemStack cur = inv.getItem(slot);
        int max = max(inv, kind);
        if (empty(cur)) {
            int k = Math.min(n, max);
            inv.setItem(slot, kind.asQuantity(k));
            return n - k;
        }
        if (!cur.isSimilar(kind)) return n;
        int k = Math.min(n, max - cur.getAmount());
        if (k <= 0) return n;
        inv.setItem(slot, cur.asQuantity(cur.getAmount() + k));
        return n - k;
    }

    private static int putAnywhere(Inventory inv, ItemStack kind, int n) {
        for (int i = 0; i < inv.getSize() && n > 0; i++) {
            ItemStack cur = inv.getItem(i);
            if (!empty(cur) && cur.isSimilar(kind)) n = put(inv, i, kind, n);
        }
        for (int i = 0; i < inv.getSize() && n > 0; i++) {
            if (empty(inv.getItem(i))) n = put(inv, i, kind, n);
        }
        return n;
    }

    /**
     * Another home took items that are no longer here: a player here took them too. The later
     * take loses: if it was ours, take the copy back from whoever took it here.
     */
    private void settleMissing(Block b, Stamp rs, List<Kind> missing, String theirTaker) {
        ArrayDeque<Op> q = ops.getOrDefault(Key.of(b), new ArrayDeque<>());
        for (Kind m : missing) {
            shortfalls += m.n;
            int left = m.n;
            boolean oursFirst = false;
            for (Op op : q) { // newest first
                if (left <= 0) break;
                Kind took = null;
                for (Kind k : op.net) if (k.n < 0 && k.one.isSimilar(m.one) && -k.n - k.settled > 0) took = k;
                if (took == null) continue;
                if (Hlc.ORDER.compare(op.stamp, rs) < 0) {
                    oursFirst = true; // this take and all before it came first: the other home settles
                    break;
                }
                int share = Math.min(left, -took.n - took.settled);
                took.settled += share;
                settled(op, took);
                left -= share;
                int back = reclaim(op.taker, m.one, share);
                String detail = "also taken at " + rs.getHomeId() + " by " + theirTaker + ", earlier";
                dupes.log("removed", back, name(m.one), where(b), op.taker, detail);
                dupes.log("kept", share - back, name(m.one), where(b), op.taker, detail + "; already used here");
            }
            if (left > 0 && !oursFirst) {
                // Not counted as a duplicate: nothing here says a copy was made (a hopper or the
                // world may have moved them first).
                dupes.log("missing", left, name(m.one), where(b), theirTaker,
                        "taken at " + rs.getHomeId() + " but no longer here, and no record of who took it here");
            }
        }
    }

    /**
     * Another home put in items that no longer fit: a player here filled the space at the same
     * time. The later put loses: if it was ours, that player gets the items that did not fit.
     */
    private void settleExtra(Block b, Inventory inv, Stamp rs, List<Kind> extra, String theirTaker) {
        ArrayDeque<Op> q = ops.getOrDefault(Key.of(b), new ArrayDeque<>());
        for (Kind x : extra) {
            overflows += x.n;
            Op later = null;
            boolean earlier = false;
            for (Op op : q) {
                boolean put = op.net.stream().anyMatch(k -> k.n > 0);
                if (!put) continue;
                if (Hlc.ORDER.compare(op.stamp, rs) > 0) later = op;
                else earlier = true;
                break;
            }
            int left = x.n;
            if (later != null) {
                // Ours came later: the other home put theirs in first, then found no room for ours.
                // Do the same here: take ours out, put theirs in, put ours back as far as it fits.
                List<ItemStack> ours = new ArrayList<>();
                for (Kind k : later.net) {
                    int avail = k.n - k.settled;
                    if (k.n <= 0 || avail <= 0) continue;
                    int out = takeAnywhere(inv, k.one, avail);
                    if (out > 0) ours.add(k.one.asQuantity(out));
                }
                left = putAnywhere(inv, x.one, x.n);
                for (ItemStack o : ours) {
                    int back = putAnywhere(inv, o, o.getAmount());
                    if (back <= 0) continue;
                    for (Kind k : later.net) if (k.n > 0 && k.one.isSimilar(o)) {
                        k.settled += back;
                        settled(later, k);
                    }
                    give(later.taker, o.asQuantity(back), b);
                    dupes.log("returned", back, name(o), where(b), later.taker,
                            "container full: put here after " + rs.getHomeId() + " filled it");
                }
            } else if (earlier) {
                dupes.log("returned", left, name(x.one), where(b), theirTaker,
                        "container full: " + rs.getHomeId() + " gives them back");
                left = 0;
            }
            if (left > 0) {
                b.getWorld().dropItem(b.getLocation().add(0.5, 1.1, 0.5), x.one.asQuantity(left));
                dupes.log("dropped", left, name(x.one), where(b), theirTaker, "container full, no record of who filled it");
            }
        }
    }

    /** Take up to n of this kind back from a taker here. Returns how many were found. */
    int reclaim(String taker, ItemStack kind, int n) {
        if (taker.startsWith("player:")) {
            UUID id = Ids.parse(taker.substring(7));
            Player p = id == null ? null : Bukkit.getPlayer(id);
            if (p == null && id != null) {
                String there = plugin.remote().homeOf(id);
                if (there != null) {
                    plugin.getLogger().info("A copy to take back from " + id + " stays with them: they are playing at " + there);
                    return 0;
                }
                return plugin.saves().takeFromSave(id, kind, n); // offline: from their save, which loads when they next join
            }
            if (p == null) return 0;
            int got = 0;
            ItemStack cursor = p.getItemOnCursor();
            if (!empty(cursor) && cursor.isSimilar(kind)) {
                int k = Math.min(n, cursor.getAmount());
                p.setItemOnCursor(cursor.getAmount() == k ? null : cursor.asQuantity(cursor.getAmount() - k));
                got += k;
            }
            if (got < n) got += takeAnywhere(p.getInventory(), kind, n - got);
            if (got > 0) plugin.saves().send(p);
            return got;
        }
        if (taker.startsWith("block:")) {
            Block tb = Ids.block(taker.substring(6));
            if (tb == null) return 0;
            Inventory ti = inventory(tb);
            if (ti == null) return 0;
            capture(tb, "dupe");
            return takeAnywhere(ti, kind, n);
        }
        return 0;
    }

    private void give(String taker, ItemStack stack, Block near) {
        if (taker.startsWith("player:")) {
            UUID id = Ids.parse(taker.substring(7));
            Player p = id == null ? null : Bukkit.getPlayer(id);
            if (p != null) {
                for (ItemStack left : p.getInventory().addItem(stack).values()) p.getWorld().dropItem(p.getLocation(), left);
                plugin.saves().send(p);
                return;
            }
        } else if (taker.startsWith("block:")) {
            Block tb = Ids.block(taker.substring(6));
            Inventory ti = tb == null ? null : inventory(tb);
            if (ti != null) {
                capture(tb, "return");
                for (ItemStack left : ti.addItem(stack).values()) near.getWorld().dropItem(near.getLocation().add(0.5, 1.1, 0.5), left);
                return;
            }
        }
        near.getWorld().dropItem(near.getLocation().add(0.5, 1.1, 0.5), stack);
    }

    /** Test helper: move up to n items from one container to another, as a player's click would. */
    String move(Block from, Block to, int n) {
        Inventory a = inventory(from), z = inventory(to);
        if (a == null || z == null) return "Both blocks must hold items";
        capture(from, "block:" + where(to));
        capture(to, "block:" + where(from));
        int moved = 0;
        for (int i = 0; i < a.getSize() && moved < n; i++) {
            ItemStack s = a.getItem(i);
            if (empty(s)) continue;
            int k = Math.min(n - moved, s.getAmount());
            ItemStack part = s.asQuantity(k);
            int left = z.addItem(part).values().stream().mapToInt(ItemStack::getAmount).sum();
            int done = k - left;
            if (done > 0) a.setItem(i, s.getAmount() == done ? null : s.asQuantity(s.getAmount() - done));
            moved += done;
            if (left > 0) break;
        }
        return "Moved " + moved;
    }

    /** Test helper: an offline player takes up to n items, as their click would have; they land in their save. */
    String playerTake(Block from, UUID player, int n) {
        Inventory a = inventory(from);
        if (a == null) return "That block holds no items";
        capture(from, "player:" + player);
        int took = 0;
        for (int i = 0; i < a.getSize() && took < n; i++) {
            ItemStack s = a.getItem(i);
            if (empty(s)) continue;
            int k = Math.min(n - took, s.getAmount());
            plugin.saves().giveToSave(player, s.asQuantity(k));
            a.setItem(i, s.getAmount() == k ? null : s.asQuantity(s.getAmount() - k));
            took += k;
        }
        return "Took " + took;
    }

    /**
     * Change a block for another home's change or a repair. Breaking a block that holds items
     * spills them; the home where it was broken shares its own drops, so here they must not spill.
     */
    static void setQuietly(Block b, org.bukkit.block.data.BlockData data) {
        setQuietly(b, data, false);
    }

    /**
     * physics: also tell the neighbours, as a player's change would. The home running the chunk
     * does this for redstone parts changed at another home (a lever flipped there), so the
     * circuit runs here and the result is shared (Machines.powered).
     */
    static void setQuietly(Block b, org.bukkit.block.data.BlockData data, boolean physics) {
        if (b.getType() != data.getMaterial()) {
            org.bukkit.block.BlockState st = b.getState(false);
            if (st instanceof org.bukkit.inventory.BlockInventoryHolder h) h.getInventory().clear();
            if (st instanceof org.bukkit.block.Campfire c) for (int i = 0; i < c.getSize(); i++) c.setItem(i, null);
        }
        b.setBlockData(data, physics);
    }

    /** A block that gives, carries or takes redstone power. */
    static boolean redstone(org.bukkit.block.data.BlockData d) {
        if (d instanceof org.bukkit.block.data.Powerable || d instanceof org.bukkit.block.data.AnaloguePowerable) return true;
        return switch (d.getMaterial()) {
            case REDSTONE_BLOCK, REDSTONE_TORCH, REDSTONE_WALL_TORCH, REDSTONE_LAMP, REDSTONE_WIRE,
                 PISTON, STICKY_PISTON, TNT, NOTE_BLOCK -> true;
            default -> false;
        };
    }

    /** Test helper: what a container holds, as "slot:item:count" words. */
    static String dump(Block b) {
        Inventory inv = inventory(b);
        if (inv == null) return "none";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (empty(s)) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(i).append(':').append(name(s)).append(':').append(s.getAmount());
        }
        return sb.isEmpty() ? "empty" : sb.toString();
    }

    List<String> status() {
        return List.of("Containers: " + sent + " change(s) sent, " + applied + " applied (" + repeats + " already held); "
                + shortfalls + " item(s) taken twice, " + overflows + " that no longer fit");
    }
}
