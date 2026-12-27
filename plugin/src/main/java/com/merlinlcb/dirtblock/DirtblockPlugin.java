package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldSaveEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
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
    private Hlc hlc;
    private BlockStamps stamps;
    private Clashes clashes;
    private ChunkChecker checker;
    private PluginVotes votes;
    private volatile boolean reconnected;
    private boolean wasConnected;
    boolean debug;

    SyncLink link() { return link; }
    RemotePlayers remote() { return remote; }
    Hlc hlc() { return hlc; }
    BlockStamps stamps() { return stamps; }
    SharedItems items() { return items; }
    LocalWatcher watcher() { return watcher; }
    ChunkChecker checker() { return checker; }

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
        hlc = new Hlc(getDataFolder().toPath().resolve("stamps.properties"), getLogger());
        stamps = new BlockStamps(this, hlc);
        clashes = new Clashes(this, getDataFolder().toPath());
        checker = new ChunkChecker(this, getDataFolder().toPath());
        watcher = new LocalWatcher(this);
        applied = new Applied(getDataFolder().toPath().resolve("applied.properties"), getLogger());
        link = new SyncLink(getConfig().getInt("sync-port", 25580), getLogger(),
                () -> Envelope.newBuilder().setHave(applied.have()).build(),
                () -> reconnected = true, getDataFolder().toPath().resolve("unsent.bin"));
        link.stamper = hlc;
        items = new SharedItems(this);
        items.loadGone(getDataFolder().toPath().resolve("items-gone.txt"));
        world = new SharedWorld(this, getDataFolder().toPath().resolve("clock.properties"));
        getServer().getPluginManager().registerEvents(remote, this);
        getServer().getPluginManager().registerEvents(world, this);
        getServer().getPluginManager().registerEvents(stamps, this);
        getServer().getPluginManager().registerEvents(clashes, this);
        getServer().getPluginManager().registerEvents(watcher, this);
        getServer().getPluginManager().registerEvents(items, this);
        votes = new PluginVotes(this);
        getServer().getPluginManager().registerEvents(votes, this);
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
            // Tells the sync service this is a clean stop: approved plugins are installed now.
            link.send(Envelope.newBuilder().setGoodbye(com.merlinlcb.dirtblock.proto.Goodbye.newBuilder()
                    .setHomeId(hlc.homeId())).build(), true); // never spooled: a stale one would hide a crash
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
        if (stamps != null) stamps.flush();
        if (hlc != null) hlc.save();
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
            votes.linkUp();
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
        if (Bukkit.getCurrentTick() % 10 == 5) checker.tick();
    }

    private void receive(Envelope env) {
        if (debug && !env.hasPose() && !env.hasAction()) getLogger().info("from sync: " + env.getBodyCase() + (env.hasChange() ? " " + env.getChange().getBodyCase() + " seq " + env.getChange().getHomeSeq() : ""));
        switch (env.getBodyCase()) {
            case CHANGE -> receiveChange(env.getChange());
            case POSE -> remote.pose(env.getPose());
            case ACTION -> remote.action(env.getAction());
            case PRESENCE -> remote.presence(env.getPresence());
            case GOODBYE -> remote.homeGone(env.getGoodbye().getHomeId());
            case HELLO -> hlc.setHomeId(env.getHello().getHomeId());
            case CHECK -> checker.receive(env.getCheck());
            case SECTIONS -> checker.receive(env.getSections());
            case NOTICE -> votes.receive(env.getNotice());
            default -> {}
        }
    }

    private void receiveChange(Change c) {
        // A catch-up can repeat changes that also came live; apply each once.
        if (!applied.mark(c.getStamp().getHomeId(), c.getHomeSeq())) return;
        hlc.observe(c.getStamp()); // anything changed here from now on comes after this
        switch (c.getBodyCase()) {
            case BLOCK -> clashes.apply(c);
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
            // Test helper: change a block here without telling anyone, as a missed change would.
            // "stamped" also gives it a fresh stamp, as if the change had been made and then lost.
            case "setquiet" -> {
                if (args.length < 5) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                b.setBlockData(Bukkit.createBlockData(args[4]), false);
                if (args.length > 5 && args[5].equals("stamped")) stamps.put(b, new BlockStamps.Rec(hlc.now(), null, List.of()));
                sender.sendMessage("Quietly set " + b.getX() + " " + b.getY() + " " + b.getZ() + " to " + args[4]);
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
            case "clashes" -> {
                List<String> lines = clashes.recent(args.length > 1 ? Integer.parseInt(args[1]) : 10);
                if (lines.isEmpty()) sender.sendMessage("No clashes.");
                lines.forEach(sender::sendMessage);
            }
            case "restore" -> {
                if (args.length < 3 || !(args[2].equals("kept") || args[2].equals("lost"))) {
                    sender.sendMessage("Usage: /dirtblock restore <clash number> kept|lost");
                    return true;
                }
                sender.sendMessage(clashes.restore(Integer.parseInt(args[1]), args[2].equals("lost")));
            }
            case "check" -> {
                if (sender instanceof Player p) {
                    checker.sendCheck(new ChunkChecker.ChunkKey(p.getWorld(), p.getLocation().getBlockX() >> 4,
                            p.getLocation().getBlockZ() >> 4), true);
                    sender.sendMessage("Checking this chunk with the other homes.");
                } else if (args.length >= 3) {
                    checker.sendCheck(new ChunkChecker.ChunkKey(Bukkit.getWorlds().getFirst(),
                            Integer.parseInt(args[1]), Integer.parseInt(args[2])), true);
                    sender.sendMessage("Checking chunk " + args[1] + "," + args[2] + " with the other homes.");
                }
                checker.status().forEach(sender::sendMessage);
            }
            case "say" -> {
                String text = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
                UUID id = sender instanceof Player p ? p.getUniqueId() : null;
                watcher.sendChat(id, sender.getName(), text);
                getServer().sendMessage(Component.text("<" + sender.getName() + "> " + text));
            }
            case "propose", "vote", "plugins" -> { return votes.command(sender, sub, args); }
            default -> { return false; }
        }
        return true;
    }
}
