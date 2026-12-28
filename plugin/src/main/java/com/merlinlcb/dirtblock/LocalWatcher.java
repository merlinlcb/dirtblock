package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.merlinlcb.dirtblock.proto.BlockChange;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.ChatMessage;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.PlayerAction;
import com.merlinlcb.dirtblock.proto.PlayerPose;
import com.merlinlcb.dirtblock.proto.PlayerPresence;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Watches what happens at this home and sends it to the sync service. */
final class LocalWatcher implements Listener {
    private static final BlockFace[] AROUND = {
            BlockFace.SELF, BlockFace.UP, BlockFace.DOWN,
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};

    private final DirtblockPlugin plugin;
    private final Map<UUID, PlayerPose> lastPose = new HashMap<>();
    private final Map<UUID, ByteString> lastGear = new HashMap<>();
    /** Blocks touched this tick and their state before, checked next tick. */
    private final Map<Block, String> touched = new LinkedHashMap<>();
    /** Who changed each touched block, if a player did; and whether they placed it (vs. a neighbour reshaping). */
    private final Map<Block, UUID> actor = new HashMap<>();
    private final Map<Block, Boolean> placed = new HashMap<>();
    /** What breaking a touched block dropped. */
    private final Map<Block, List<UUID>> drops = new HashMap<>();
    private boolean checkScheduled;
    private static final int PER_TICK = 4000;
    private long bigWarned;
    /** How many ticks each block has been seen mid-push. */
    private final Map<Block, Integer> movingTries = new HashMap<>();

    LocalWatcher(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    // ---- players ------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        plugin.remote().localJoined(e.getPlayer().getUniqueId());
        sendPresence(e.getPlayer(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        sendPresence(e.getPlayer(), false);
        lastPose.remove(id);
        lastGear.remove(id);
    }

    /** Players a plugin hid from other homes (DirtblockApi.setHidden). */
    private final java.util.Set<UUID> apiHidden = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** The nickname and hidden flag last sent per player, to resend presence when they change. */
    private final Map<UUID, String> lastLook = new HashMap<>();

    void setHidden(Player p, boolean hidden) {
        if (hidden ? apiHidden.add(p.getUniqueId()) : apiHidden.remove(p.getUniqueId())) sendPresence(p, true);
    }

    /** Vanished: hidden by a plugin through the API or by the usual "vanished" metadata. */
    private boolean hidden(Player p) {
        if (apiHidden.contains(p.getUniqueId())) return true;
        for (org.bukkit.metadata.MetadataValue v : p.getMetadata("vanished")) if (v.asBoolean()) return true;
        return false;
    }

    private String look(Player p) {
        return Ids.display(p) + "|" + hidden(p);
    }

    void sendPresence(Player p, boolean online) {
        PlayerPresence.Builder b = PlayerPresence.newBuilder()
                .setPlayerId(Ids.bytes(p.getUniqueId()))
                .setName(p.getName())
                .setOnline(online);
        if (online) {
            b.setDisplay(Ids.display(p)).setHidden(hidden(p));
            lastLook.put(p.getUniqueId(), look(p));
        } else {
            lastLook.remove(p.getUniqueId());
            apiHidden.remove(p.getUniqueId());
        }
        for (ProfileProperty prop : p.getPlayerProfile().getProperties()) {
            if (prop.getName().equals("textures")) {
                b.setSkinValue(prop.getValue());
                if (prop.getSignature() != null) b.setSkinSignature(prop.getSignature());
            }
        }
        plugin.link().send(Envelope.newBuilder().setPresence(b).build(), true);
        if (online) {
            // Make the next tick send pose and gear even if nothing changed.
            lastPose.remove(p.getUniqueId());
            lastGear.remove(p.getUniqueId());
        }
    }

    /** After the sync link (re)connects: announce everyone again. */
    void resendAll() {
        for (Player p : Bukkit.getOnlinePlayers()) sendPresence(p, true);
    }

    /** Every tick: send poses that changed, plus everyone every 2 seconds so new homes catch up. */
    void tick(long tick) {
        boolean refresh = tick % 40 == 0;
        boolean gear = tick % 5 == 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (refresh && !look(p).equals(lastLook.get(p.getUniqueId()))) sendPresence(p, true); // new nickname, vanished
            if (p.isDead()) continue; // on the respawn screen: other homes showed the death; nothing to place
            UUID id = p.getUniqueId();
            Location l = p.getLocation();
            PlayerPose pose = PlayerPose.newBuilder()
                    .setPlayerId(Ids.bytes(id))
                    .setDimension(Ids.dimension(l.getWorld()))
                    .setX(l.getX()).setY(l.getY()).setZ(l.getZ())
                    .setYaw(p.getBodyYaw()).setHeadYaw(l.getYaw()).setPitch(l.getPitch())
                    .setPose(p.getPose().name())
                    .setGameMode(p.getGameMode().name())
                    .build();
            PlayerPose prev = lastPose.get(id);
            if (refresh || prev == null || !pose.equals(prev)) {
                lastPose.put(id, pose);
                plugin.link().send(Envelope.newBuilder().setPose(pose.toBuilder().setTick(tick)).build(), true);
            }
            if (gear) {
                ByteString items = gearOf(p);
                if (refresh || !items.equals(lastGear.get(id))) {
                    lastGear.put(id, items);
                    plugin.link().send(Envelope.newBuilder().setAction(PlayerAction.newBuilder()
                            .setPlayerId(Ids.bytes(id)).setAction("equipment")
                            .setEquipment(items).setTick(tick)).build(), true);
                }
            }
        }
    }

    private static ByteString gearOf(Player p) {
        EntityEquipment eq = p.getEquipment();
        ItemStack[] items = {eq.getItemInMainHand(), eq.getItemInOffHand(),
                eq.getHelmet(), eq.getChestplate(), eq.getLeggings(), eq.getBoots()};
        for (int i = 0; i < items.length; i++) if (items[i] == null) items[i] = ItemStack.empty();
        return ByteString.copyFrom(ItemStack.serializeItemsAsBytes(items));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSwing(PlayerAnimationEvent e) {
        String action = e.getAnimationType() == PlayerAnimationType.OFF_ARM_SWING ? "swing_off" : "swing";
        plugin.link().send(Envelope.newBuilder().setAction(PlayerAction.newBuilder()
                .setPlayerId(Ids.bytes(e.getPlayer().getUniqueId())).setAction(action)
                .setTick(Bukkit.getCurrentTick())).build(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        String text = PlainTextComponentSerializer.plainText().serialize(e.message());
        sendChat(e.getPlayer().getUniqueId(), e.getPlayer().getName(), text, Ids.display(e.getPlayer()));
    }

    void sendChat(UUID id, String name, String text) {
        sendChat(id, name, text, "");
    }

    void sendChat(UUID id, String name, String text, String display) {
        Change.Builder c = Change.newBuilder()
                .setChat(ChatMessage.newBuilder().setText(text).setPlayerName(name).setDisplay(display));
        if (id != null) c.setPlayerId(Ids.bytes(id));
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
    }

    /** A player here was hurt: other homes play the flash and the sound on their mannequin. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHurt(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p) || e.getFinalDamage() <= 0) return;
        if (p.getScoreboardTags().contains(RemotePlayers.TAG)) return;
        action(p, "hurt:" + e.getCause().name());
    }

    /** A player here died: other homes play the death on their mannequin. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerDeath(org.bukkit.event.entity.PlayerDeathEvent e) {
        action(e.getPlayer(), "death");
    }

    private void action(Player p, String action) {
        plugin.link().send(Envelope.newBuilder().setAction(PlayerAction.newBuilder()
                .setPlayerId(Ids.bytes(p.getUniqueId())).setAction(action)
                .setTick(Bukkit.getCurrentTick())).build(), true);
    }

    /** Remote players can't be hurt here: they are only pictures of someone elsewhere. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity().getScoreboardTags().contains(RemotePlayers.TAG)) e.setCancelled(true);
    }

    // ---- blocks -------------------------------------------------------------------------
    // Each event notes the block and its neighbours as they were; next tick, whatever differs
    // is sent. That catches both halves of doors and beds and the shapes of fences and panes.

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (e instanceof BlockMultiPlaceEvent m) {
            for (BlockState s : m.getReplacedBlockStates()) touch(s.getBlock(), s.getBlockData().getAsString());
        } else {
            touch(e.getBlock(), e.getBlockReplacedState().getBlockData().getAsString());
        }
        actor.put(e.getBlock(), e.getPlayer().getUniqueId());
        placed.put(e.getBlock(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        touch(e.getBlock(), null);
        actor.put(e.getBlock(), e.getPlayer().getUniqueId());
    }

    /** Remember what breaking it dropped: if another home broke the same block, only one drop counts. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrop(BlockDropItemEvent e) {
        List<UUID> ids = new ArrayList<>();
        for (org.bukkit.entity.Item it : e.getItems()) ids.add(it.getUniqueId());
        if (!ids.isEmpty()) drops.put(e.getBlock(), ids);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        touch(e.getBlock(), null);
        actor.put(e.getBlock(), e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) {
        touch(e.getBlock(), null);
        actor.put(e.getBlock(), e.getPlayer().getUniqueId());
    }

    // The world changing blocks by itself at this home: explosions, fire, melting and freezing,
    // falling sand, endermen, trampled farmland, pistons. Only the home that runs the chunk lets
    // these happen (Machines cancels them elsewhere), so each is shared once. Growth and spreading
    // are shared by Machines.

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        for (Block b : e.blockList()) touch(b, null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        for (Block b : e.blockList()) touch(b, null);
        touch(e.getBlock(), null); // the bed or anchor that went off
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) { touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onIgnite(BlockIgniteEvent e) { touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFade(BlockFadeEvent e) { touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onForm(BlockFormEvent e) { touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDecay(LeavesDecayEvent e) { touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        if (e.getEntity().getScoreboardTags().contains(RemotePlayers.TAG)) return;
        touch(e.getBlock(), null);
    }

    /** Blocks physics breaks in a chain: the sugar cane above a broken one, a torch on a broken wall. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDestroy(com.destroystokyo.paper.event.block.BlockDestroyEvent e) { touch(e.getBlock(), null); }

    /** Opening doors and gates, flipping levers, pressing buttons, eating cake, tuning note blocks... */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onInteract(org.bukkit.event.player.PlayerInteractEvent e) {
        Block b = e.getClickedBlock();
        if (b == null || e.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return;
        if (e.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
                && e.getAction() != org.bukkit.event.block.Action.PHYSICAL) return;
        touch(b, null);
        actor.putIfAbsent(b, e.getPlayer().getUniqueId());
    }

    /** Bonemeal a player used: what grew is shared (growing by itself is not). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFertilize(org.bukkit.event.block.BlockFertilizeEvent e) {
        touch(e.getBlock(), null);
        for (BlockState s : e.getBlocks()) touch(s.getBlock(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTreeGrow(org.bukkit.event.world.StructureGrowEvent e) {
        if (!e.isFromBonemeal()) return;
        touch(e.getLocation().getBlock(), null);
        for (BlockState s : e.getBlocks()) touch(s.getBlock(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSponge(org.bukkit.event.block.SpongeAbsorbEvent e) {
        touch(e.getBlock(), null);
        for (BlockState s : e.getBlocks()) touch(s.getBlock(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCauldron(org.bukkit.event.block.CauldronLevelChangeEvent e) { touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPrime(org.bukkit.event.block.TNTPrimeEvent e) { touch(e.getBlock(), null); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        touchPiston(e.getBlock(), e.getBlocks(), e.getDirection());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        touchPiston(e.getBlock(), e.getBlocks(), e.getDirection());
    }

    private void touchPiston(Block piston, List<Block> moved, BlockFace dir) {
        touch(piston, null);
        touch(piston.getRelative(dir), null);
        touch(piston.getRelative(dir, 2), null);
        for (Block b : moved) {
            touch(b, null);
            touch(b.getRelative(dir), null);
            touch(b.getRelative(dir.getOppositeFace()), null);
        }
    }

    /** Note a block (and its neighbours) before it changes. before = null reads it now. */
    void touch(Block b, String before) {
        plugin.containers().sendPending(b); // a container's held-back moves go out before the block changes
        for (BlockFace f : AROUND) {
            Block n = b.getRelative(f);
            String was = (f == BlockFace.SELF && before != null) ? before : n.getBlockData().getAsString();
            touched.putIfAbsent(n, was);
        }
        if (!checkScheduled) {
            checkScheduled = true;
            // A delay of 1, never 0: a task asking for 0 from inside a task runs again in the same
            // tick, and a block still mid-push would loop there forever (the server froze so).
            Bukkit.getScheduler().runTaskLater(plugin, this::sendTouched, 1);
        }
    }

    private void sendTouched() {
        checkScheduled = false;
        List<Map.Entry<Block, String>> list = new ArrayList<>(touched.entrySet());
        touched.clear();
        // At most so many a tick, the rest next tick: a huge batch must not stall the server.
        boolean more = false;
        if (list.size() > PER_TICK) {
            long t = System.currentTimeMillis();
            if (t - bigWarned > 60_000) {
                bigWarned = t;
                Block f = list.getFirst().getKey();
                plugin.getLogger().warning(list.size() + " touched blocks waiting to be shared (first at "
                        + f.getX() + " " + f.getY() + " " + f.getZ() + "); sending " + PER_TICK + " a tick");
            }
            for (Map.Entry<Block, String> e : list.subList(PER_TICK, list.size())) touched.putIfAbsent(e.getKey(), e.getValue());
            list = list.subList(0, PER_TICK);
            more = true;
        }
        Map<Block, UUID> actors = new HashMap<>(actor);
        Map<Block, Boolean> places = new HashMap<>(placed);
        Map<Block, List<UUID>> dropped = new HashMap<>(drops);
        if (more) {
            for (Map.Entry<Block, String> e : list) { actor.remove(e.getKey()); placed.remove(e.getKey()); drops.remove(e.getKey()); }
        } else {
            actor.clear();
            placed.clear();
            drops.clear();
        }
        boolean moving = false;
        for (Map.Entry<Block, String> e : list) {
            Block b = e.getKey();
            String now = b.getBlockData().getAsString();
            if (now.equals(e.getValue())) continue;
            if (b.getType() == org.bukkit.Material.MOVING_PISTON) {
                // Mid-push: look again next tick, when the block has landed. A push takes 2 ticks;
                // one that never lands (a broken piston block) is let go after 40.
                int tries = movingTries.merge(b, 1, Integer::sum);
                if (tries <= 40) {
                    touched.putIfAbsent(b, e.getValue());
                    moving = true;
                } else movingTries.remove(b);
                continue;
            }
            movingTries.remove(b);
            UUID who = actors.get(b);
            boolean wasPlaced = places.containsKey(b);
            List<UUID> broke = dropped.getOrDefault(b, List.of());
            BlockChange.Builder bc = BlockChange.newBuilder()
                    .setDimension(Ids.dimension(b.getWorld()))
                    .setX(b.getX()).setY(b.getY()).setZ(b.getZ())
                    .setOldState(e.getValue()).setNewState(now)
                    .setPlaced(wasPlaced);
            for (UUID d : broke) bc.addDrops(Ids.bytes(d));
            // A block placed with items in it (a filled shulker box) brings them along.
            org.bukkit.inventory.Inventory held = wasPlaced ? SharedContainers.inventory(b) : null;
            if (held != null && !held.isEmpty()) {
                bc.setBlockEntity(com.google.protobuf.ByteString.copyFrom(ItemStack.serializeItemsAsBytes(held.getContents())));
            }
            String data = TileData.read(b);
            if (data != null) bc.setBlockData(data);
            // Stamped here, so the block knows its stamp now: a late, older change will not undo it.
            com.merlinlcb.dirtblock.proto.Stamp stamp = plugin.hlc().now();
            plugin.stamps().put(b, new BlockStamps.Rec(stamp, wasPlaced ? who : null, broke));
            Change.Builder c = Change.newBuilder().setStamp(stamp).setBlock(bc);
            if (who != null) c.setPlayerId(Ids.bytes(who));
            if (plugin.debug) plugin.getLogger().info("sending " + b.getX() + " " + b.getY() + " " + b.getZ() + " " + now);
            plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
            plugin.checker().changed(b);
        }
        if ((moving || more) && !checkScheduled) {
            checkScheduled = true;
            Bukkit.getScheduler().runTaskLater(plugin, this::sendTouched, 1);
        }
    }
}
