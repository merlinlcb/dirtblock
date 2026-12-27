package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.BlockChange;
import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldSaveEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.UUID;

public final class DirtblockPlugin extends JavaPlugin implements Listener {
    private static final int MAX_FRAMES_PER_TICK = 5000;
    /** Chat older than this is not shown when it arrives in a catch-up. */
    private static final long OLD_CHAT_MS = 2 * 60_000;

    private SyncLink link;
    private RemotePlayers remote;
    private LocalWatcher watcher;
    private SharedItems items;
    private Applied applied;
    private SharedWorld world;
    private volatile boolean reconnected;
    private boolean wasConnected;
    boolean debug;

    SyncLink link() { return link; }
    RemotePlayers remote() { return remote; }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!getServer().getOnlineMode()) {
            if (!getConfig().getBoolean("allow-offline-mode-for-testing", false)) {
                getLogger().severe("Dirtblock needs online-mode=true: player ids must be the same at every home. Disabled.");
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
            getLogger().warning("TEST ONLY: running with online-mode=false. Anyone who can reach this server can "
                    + "pick any name, and offline player ids differ from real ones. Never use this for real play.");
        }
        debug = getConfig().getBoolean("debug", false);
        remote = new RemotePlayers();
        remote.sweep();
        watcher = new LocalWatcher(this);
        applied = new Applied(getDataFolder().toPath().resolve("applied.properties"), getLogger());
        link = new SyncLink(getConfig().getInt("sync-port", 25580), getLogger(),
                () -> Envelope.newBuilder().setHave(applied.have()).build(),
                () -> reconnected = true, getDataFolder().toPath().resolve("unsent.bin"));
        items = new SharedItems(this);
        items.loadGone(getDataFolder().toPath().resolve("items-gone.txt"));
        world = new SharedWorld(this, getDataFolder().toPath().resolve("clock.properties"));
        getServer().getPluginManager().registerEvents(world, this);
        getServer().getPluginManager().registerEvents(watcher, this);
        getServer().getPluginManager().registerEvents(items, this);
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 1L, 1L);
        link.start();
    }

    @Override
    public void onDisable() {
        if (link != null) {
            if (watcher != null) {
                for (Player p : Bukkit.getOnlinePlayers()) watcher.sendPresence(p, false);
            }
            link.flush(1000);
            link.stop();
        }
        if (remote != null) remote.clear();
        saveState();
    }

    /** What the world holds from other homes is saved alongside the world itself. */
    @EventHandler
    public void onWorldSave(WorldSaveEvent e) {
        if (e.getWorld().equals(Bukkit.getWorlds().getFirst())) saveState();
    }

    private void saveState() {
        if (applied != null) applied.save();
        if (items != null) items.saveGone();
        if (world != null) world.save();
    }

    private void tick() {
        boolean connected = link.connected();
        if (wasConnected && !connected) {
            remote.clear();
            world.linkDown();
        }
        wasConnected = connected;
        if (reconnected) {
            reconnected = false;
            watcher.resendAll();
            world.linkUp();
        }
        Envelope env;
        int n = 0;
        while (n++ < MAX_FRAMES_PER_TICK && (env = link.inbound.poll()) != null) {
            try {
                receive(env);
            } catch (RuntimeException e) {
                getLogger().warning("Could not apply a frame from sync: " + e);
            }
        }
        watcher.tick(Bukkit.getCurrentTick());
        if (Bukkit.getCurrentTick() % 20 == 0) world.tick();
    }

    private void receive(Envelope env) {
        if (debug && !env.hasPose() && !env.hasAction()) getLogger().info("from sync: " + env.getBodyCase() + (env.hasChange() ? " " + env.getChange().getBodyCase() + " seq " + env.getChange().getHomeSeq() : ""));
        switch (env.getBodyCase()) {
            case CHANGE -> receiveChange(env.getChange());
            case POSE -> remote.pose(env.getPose());
            case ACTION -> remote.action(env.getAction());
            case PRESENCE -> remote.presence(env.getPresence());
            case GOODBYE -> remote.homeGone(env.getGoodbye().getHomeId());
            default -> {}
        }
    }

    private void receiveChange(Change c) {
        // A catch-up can repeat changes that also came live; apply each once.
        if (!applied.mark(c.getStamp().getHomeId(), c.getHomeSeq())) return;
        switch (c.getBodyCase()) {
            case BLOCK -> applyBlock(c.getBlock());
            case ITEM -> items.receive(c.getItem());
            case CLOCK -> world.receive(c.getClock());
            case WEATHER -> world.receive(c.getWeather());
            case CHAT -> {
                if (System.currentTimeMillis() - c.getStamp().getTimeMs() > OLD_CHAT_MS) return;
                String name = c.getChat().getPlayerName();
                String text = c.getChat().getText();
                getServer().sendMessage(Component.text(name.isEmpty() ? text : "<" + name + "> " + text));
            }
            default -> {}
        }
    }

    /** Set the block without physics: the home that made the change sends its neighbours too. */
    private void applyBlock(BlockChange bc) {
        World w = Ids.world(bc.getDimension());
        if (w == null) {
            getLogger().warning("Block change for unknown world " + bc.getDimension());
            return;
        }
        BlockData data = Bukkit.createBlockData(bc.getNewState());
        Block b = w.getBlockAt(bc.getX(), bc.getY(), bc.getZ());
        b.setBlockData(data, false);
        if (debug) getLogger().info("applied " + bc.getX() + " " + bc.getY() + " " + bc.getZ() + " " + bc.getNewState());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "status" : args[0].toLowerCase();
        switch (sub) {
            case "status" -> {
                sender.sendMessage("Dirtblock: sync " + (link.connected() ? "connected" : "NOT connected")
                        + ", " + remote.count() + " remote player(s)");
                remote.list().values().forEach(s -> sender.sendMessage("  " + s));
            }
            // Test helpers: act as if a player had placed a block or chatted.
            case "setblock" -> {
                if (args.length < 5) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                watcher.touch(b, null);
                b.setBlockData(Bukkit.createBlockData(args[4]), true);
                sender.sendMessage("Set " + b.getX() + " " + b.getY() + " " + b.getZ() + " to " + args[4]);
            }
            case "drop" -> {
                if (args.length < 5) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                org.bukkit.Material mat = org.bukkit.Material.matchMaterial(args[4]);
                if (mat == null) return false;
                int count = args.length > 5 ? Integer.parseInt(args[5]) : 1;
                w.dropItem(new org.bukkit.Location(w, Double.parseDouble(args[1]), Double.parseDouble(args[2]),
                        Double.parseDouble(args[3])), new org.bukkit.inventory.ItemStack(mat, count));
                sender.sendMessage("Dropped " + count + " " + mat.getKey());
            }
            case "getblock" -> {
                if (args.length < 4) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                sender.sendMessage("Block " + b.getX() + " " + b.getY() + " " + b.getZ() + " is " + b.getBlockData().getAsString());
            }
            case "say" -> {
                String text = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
                UUID id = sender instanceof Player p ? p.getUniqueId() : null;
                watcher.sendChat(id, sender.getName(), text);
                getServer().sendMessage(Component.text("<" + sender.getName() + "> " + text));
            }
            default -> { return false; }
        }
        return true;
    }
}
