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
    private final Perf perf = new Perf();
    private RemotePlayers remote;
    private LocalWatcher watcher;
    private DirtblockApi api;
    private SharedItems items;
    private Applied applied;
    /** Own changes the sync service sent back after a crash. */
    private int replayed;
    private SharedWorld world;
    private Hlc hlc;
    private BlockStamps stamps;
    private Clashes clashes;
    private ChunkChecker checker;
    private PluginVotes votes;
    private SharedSettings settings;
    private Backups backups;
    private Rollback rollback;
    private SharedSigns signs;
    private SharedTiles tiles;
    private Maintenance maintenance;
    private Protect protect;
    private SharedContainers containers;
    private PlayerSaves saves;
    private Dupes dupes;
    private Runners runners;
    private SharedMobs mobs;
    private Combat combat;
    private RemoteCommands commands;
    private Machines machines;
    private Snapshots snapshots;
    private volatile boolean reconnected;
    private boolean wasConnected;
    boolean debug;

    SyncLink link() { return link; }
    String jarPath() { return getFile().getAbsolutePath(); }
    RemotePlayers remote() { return remote; }
    PluginVotes votes() { return votes; }
    SharedSettings settings() { return settings; }
    Maintenance maintenance() { return maintenance; }
    Applied applied() { return applied; }
    Snapshots snapshots() { return snapshots; }
    Backups backups() {
        return backups;
    }

    Clashes clashes() {
        return clashes;
    }

    Protect protect() { return protect; }
    Hlc hlc() { return hlc; }
    BlockStamps stamps() { return stamps; }
    SharedItems items() { return items; }
    LocalWatcher watcher() { return watcher; }

    /** For other plugins: see DirtblockApi. */
    public DirtblockApi api() { return api; }
    ChunkChecker checker() { return checker; }
    SharedContainers containers() { return containers; }
    PlayerSaves saves() { return saves; }
    Dupes dupes() { return dupes; }
    Runners runners() { return runners; }
    SharedSigns signs() { return signs; }
    SharedTiles tiles() { return tiles; }
    SharedMobs mobs() { return mobs; }

    /** Before any world loads: put a downloaded world copy in place, if there is one. */
    @Override
    public void onLoad() {
        Snapshots.installAtStart(getDataFolder().toPath(), getServer().getWorldContainer().toPath(), getLogger());
    }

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
        remote = new RemotePlayers(getLogger());
        remote.sweep();
        hlc = new Hlc(getDataFolder().toPath().resolve("stamps.properties"), getLogger());
        stamps = new BlockStamps(this, hlc);
        clashes = new Clashes(this, getDataFolder().toPath());
        checker = new ChunkChecker(this, getDataFolder().toPath());
        watcher = new LocalWatcher(this);
        api = new DirtblockApi(this);
        getServer().getServicesManager().register(DirtblockApi.class, api, this, org.bukkit.plugin.ServicePriority.Normal);
        applied = new Applied(getDataFolder().toPath().resolve("applied.properties"), getLogger());
        link = new SyncLink(getConfig().getInt("sync-port", 25580), getLogger(),
                () -> Envelope.newBuilder().setHave(applied.have()).build(),
                () -> reconnected = true, getDataFolder().toPath().resolve("unsent.bin"));
        link.stamper = hlc;
        link.perf = perf;
        dupes = new Dupes(this, getDataFolder().toPath());
        BlockStamps containerStamps = new BlockStamps(this, hlc, "container-stamps");
        containers = new SharedContainers(this, containerStamps, dupes);
        saves = new PlayerSaves(this, getDataFolder().toPath().resolve("players"));
        items = new SharedItems(this);
        items.loadGone(getDataFolder().toPath().resolve("items-gone.txt"));
        items.loadTakes(getDataFolder().toPath().resolve("drop-takes.txt"));
        containers.loadTakes(getDataFolder().toPath().resolve("container-takes.txt"));
        world = new SharedWorld(this, getDataFolder().toPath().resolve("clock.properties"));
        // First, so its LOWEST handlers cancel before anyone else sees the event.
        maintenance = new Maintenance(this);
        getServer().getPluginManager().registerEvents(maintenance, this);
        protect = new Protect(this);
        getServer().getPluginManager().registerEvents(protect, this);
        getServer().getPluginManager().registerEvents(remote, this);
        signs = new SharedSigns(this);
        getServer().getPluginManager().registerEvents(signs, this);
        tiles = new SharedTiles(this);
        getServer().getPluginManager().registerEvents(tiles, this);
        getServer().getPluginManager().registerEvents(world, this);
        getServer().getPluginManager().registerEvents(stamps, this);
        getServer().getPluginManager().registerEvents(clashes, this);
        getServer().getPluginManager().registerEvents(watcher, this);
        getServer().getPluginManager().registerEvents(items, this);
        getServer().getPluginManager().registerEvents(containerStamps, this);
        getServer().getPluginManager().registerEvents(containers, this);
        getServer().getPluginManager().registerEvents(saves, this);
        runners = new Runners(this);
        mobs = new SharedMobs(this, runners);
        combat = new Combat(this, runners, mobs);
        commands = new RemoteCommands(this);
        getServer().getPluginManager().registerEvents(commands, this);
        machines = new Machines(this, runners);
        getServer().getPluginManager().registerEvents(mobs, this);
        getServer().getPluginManager().registerEvents(combat, this);
        getServer().getPluginManager().registerEvents(machines, this);
        backups = new Backups(this);
        rollback = new Rollback(this);
        votes = new PluginVotes(this);
        settings = new SharedSettings(this);
        snapshots = new Snapshots(this);
        getServer().getPluginManager().registerEvents(votes, this);
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 1L, 1L);
        Bukkit.getScheduler().runTaskTimer(this, votes::askOpen, 40L, 100L); // open votes, for tab completion
        link.start();
    }

    @Override
    public void onDisable() {
        if (checker != null) checker.saveNightly();
        if (link != null) {
            if (containers != null) {
                containers.flush();
                containers.flushTakes();
            }
            if (items != null) items.flushTakes();
            if (saves != null) {
                for (Player p : Bukkit.getOnlinePlayers()) saves.send(p);
            }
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
        if (applied != null) applied.save(); // a clean stop saves the whole world: no need to lag
    }

    /** Another plugin stopped: drop its shared-data handlers. */
    @EventHandler
    public void onPluginDisable(org.bukkit.event.server.PluginDisableEvent e) {
        if (api != null && e.getPlugin() != this) api.pluginDisabled(e.getPlugin());
    }

    /** What the world holds from other homes is saved alongside the world itself. */
    @EventHandler
    public void onWorldSave(WorldSaveEvent e) {
        if (e.getWorld().equals(Bukkit.getWorlds().getFirst())) saveState();
    }

    private void saveState() {
        // Container changes still waiting for the next tick are in the world being saved: send them now.
        if (containers != null) containers.flush();
        // Everything this home changed so far is in the saved world; anything later is sent back
        // by the sync service if this server dies before its next save.
        if (applied != null && hlc != null) applied.ownSavedUpTo(hlc.now());
        if (applied != null) applied.checkpoint();
        if (items != null) items.saveGone();
        if (world != null) world.save();
        if (stamps != null) stamps.flush();
        if (containers != null) containers.stamps().flush();
        if (hlc != null) hlc.save();
    }

    private void tick() {
        backups.tick();
        rollback.tick();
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
            runners.resendAnchors();
        }
        Envelope env;
        int n = 0;
        long t0 = System.nanoTime();
        while (n < MAX_FRAMES_PER_TICK && (env = link.inbound.poll()) != null) {
            n++;
            try {
                receive(env);
            } catch (RuntimeException e) {
                getLogger().warning("Could not apply a frame from sync: " + e);
            }
        }
        perf.applied(System.nanoTime() - t0, n);
        watcher.tick(Bukkit.getCurrentTick());
        if (Bukkit.getCurrentTick() % 10 == 0) remote.calm();
        if (Bukkit.getCurrentTick() % 20 == 0) world.tick();
        mobs.tick(Bukkit.getCurrentTick());
        if (Bukkit.getCurrentTick() % 20 == 0) {
            runners.tick();
            combat.tick();
        }
        if (Bukkit.getCurrentTick() % 10 == 5) checker.tick();
        if (Bukkit.getCurrentTick() % 100 == 50) saves.tick();
        if (Bukkit.getCurrentTick() % 1200 == 600) containers.sweep();
        if (Bukkit.getCurrentTick() % 20 == 10) {
            containers.flushTakes();
            items.flushTakes();
        }
    }

    private void receive(Envelope env) {
        if (debug && !env.hasPose() && !env.hasAction()) getLogger().info("from sync: " + env.getBodyCase() + (env.hasChange() ? " " + env.getChange().getBodyCase() + " seq " + env.getChange().getHomeSeq() : ""));
        switch (env.getBodyCase()) {
            case CHANGE -> receiveChange(env.getChange());
            case POSE -> remote.pose(env.getPose());
            case ACTION -> remote.action(env.getAction());
            case PRESENCE -> remote.presence(env.getPresence());
            case GOODBYE -> {
                remote.homeGone(env.getGoodbye().getHomeId());
                mobs.released(runners.homeGone(env.getGoodbye().getHomeId()));
            }
            case MOBS -> mobs.receive(env.getMobs());
            case HIT -> combat.receive(env.getHit());
            case COMMAND -> commands.receive(env.getCommand());
            case REPLY -> commands.receive(env.getReply());
            case HELLO -> hlc.setHomeId(env.getHello().getHomeId());
            case CHECK -> checker.receive(env.getCheck());
            case SECTIONS -> checker.receive(env.getSections());
            case NOTICE -> {
                snapshots.receive(env.getNotice());
                votes.receive(env.getNotice());
            }
            case AREAS -> protect.receive(env.getAreas());
            case HOMES -> protect.receive(env.getHomes());
            case MAINTENANCE -> maintenance.set(env.getMaintenance().getOn(), env.getMaintenance().getReason());
            default -> {}
        }
    }

    private void receiveChange(Change c) {
        long age = System.currentTimeMillis() - c.getStamp().getTimeMs();
        if (age < 30_000 && !c.getStamp().getHomeId().equals(hlc.homeId())) perf.arrived(age); // not a catch-up
        if (c.getStamp().getHomeId().equals(hlc.homeId())) {
            // Our own change, made after the last save and lost when this server died: make it again.
            hlc.observe(c.getStamp());
            replayed++;
            switch (c.getBodyCase()) {
                case BLOCK -> clashes.apply(c);
                case CONTAINER -> containers.replay(c);
                case SIGN -> signs.apply(c);
                case PLAYER -> saves.receive(c);
                default -> {}
            }
            return;
        }
        // A catch-up can repeat changes that also came live; apply each once.
        if (!applied.mark(c.getStamp().getHomeId(), c.getHomeSeq())) return;
        hlc.observe(c.getStamp()); // anything changed here from now on comes after this
        switch (c.getBodyCase()) {
            case BLOCK -> clashes.apply(c);
            case ITEM -> items.receive(c);
            case CONTAINER -> containers.apply(c);
            case SIGN -> signs.apply(c);
            case PLAYER -> saves.receive(c);
            case CLOCK -> world.receive(c.getClock());
            case WEATHER -> world.receive(c.getWeather());
            case CHAT -> {
                if (System.currentTimeMillis() - c.getStamp().getTimeMs() > OLD_CHAT_MS) return;
                String name = c.getChat().getPlayerName();
                String text = c.getChat().getText();
                if (name.isEmpty()) {
                    getServer().sendMessage(Component.text(text));
                } else {
                    Component who = Ids.component(c.getChat().getDisplay(), name);
                    getServer().sendMessage(Component.text("<").append(who).append(Component.text("> " + text)));
                }
            }
            case DATA -> api.deliver(c.getStamp().getHomeId(), c.getData());
            default -> {}
        }
    }

    private static final List<String> SUBCOMMANDS = List.of(
            "status", "vote", "plugins", "propose", "hosts", "invite", "join", "unhost", "clashes", "restore",
            "check", "nightly", "backup", "rollback", "maintenance", "claim", "unclaim", "areas", "accept",
            "decline", "homeof", "snapshot", "say", "run", "getblock", "setblock", "drop");

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("reregister")) return List.of();
        if (args.length == 0) return List.of();
        String last = args[args.length - 1].toLowerCase();
        List<String> options = tabOptions(sender, args);
        if (options == null) return null; // player names
        return options.stream().filter(o -> o.toLowerCase().startsWith(last)).toList();
    }

    /** What may go in the last word. null means online player names (the server's default). */
    private List<String> tabOptions(CommandSender sender, String[] args) {
        int n = args.length;
        if (n == 1) return SUBCOMMANDS;
        String sub = args[0].toLowerCase();
        boolean console = !(sender instanceof Player);
        // From the console, the plugin and host commands end in "as <player>"
        if (console && n >= 3 && args[n - 2].equalsIgnoreCase("as")) return null;
        return switch (sub) {
            case "vote" -> n == 2 ? votes.openIds() : n == 3 ? List.of("yes", "no") : n == 4 && console ? List.of("as") : List.of();
            case "plugins" -> n == 2 ? List.of("retry") : n == 3 && args[1].equalsIgnoreCase("retry") ? votes.openIds() : List.of();
            case "propose" -> n == 2 ? List.of("remove") : List.of();
            case "restore" -> n == 3 ? List.of("kept", "lost") : List.of();
            case "rollback" -> n == 2 ? List.of("latest") : List.of();
            case "invite", "unhost", "claim", "join" -> console && n >= 3 ? List.of("as") : List.of();
            case "accept", "decline", "homeof" -> n == 2 ? null : List.of();
            case "run" -> n == 2 ? remote.homes() : List.of();
            default -> List.of();
        };
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("reregister")) return votes.reregister(sender, args);
        String sub = args.length == 0 ? "status" : args[0].toLowerCase();
        switch (sub) {
            case "status" -> {
                sender.sendMessage("Dirtblock: sync " + (link.connected() ? "connected" : "NOT connected")
                        + ", " + remote.count() + " remote player(s)"
                        + (maintenance.on() ? ", MAINTENANCE (frozen: no contact)" : ""));
                remote.list().values().forEach(s -> sender.sendMessage("  " + s));
                containers.status().forEach(sender::sendMessage);
                sender.sendMessage("Changes: " + link.unsaved() + " waiting for the sync service, " + replayed + " of our own made again after a crash");
                saves.status().forEach(sender::sendMessage);
                sender.sendMessage(dupes.status(0).getFirst());
                mobs.status().forEach(sender::sendMessage);
                sender.sendMessage(combat.status());
                sender.sendMessage(machines.status());
                protect.status().forEach(sender::sendMessage);
                sender.sendMessage(checker.nightlyStatus());
                sender.sendMessage(backups.status());
                sender.sendMessage(signs.status());
            }
            case "backup" -> sender.sendMessage(backups.start());
            case "rollback" -> {
                // rollback <backup|latest> <radius> (a player: around where they stand) | ... <radius> <x> <z> [world]
                if (args.length < 3) {
                    List<String> names = rollback.backups().stream().map(p -> p.getFileName().toString()).toList();
                    sender.sendMessage("Usage: /dirtblock rollback <backup|latest> <radius> [x z [world]]. Backups: "
                            + (names.isEmpty() ? "none" : String.join(", ", names)));
                    return true;
                }
                int radius, x, z;
                World w;
                try {
                    radius = Integer.parseInt(args[2]);
                    if (args.length >= 5) {
                        x = Integer.parseInt(args[3]);
                        z = Integer.parseInt(args[4]);
                        w = args.length > 5 ? Ids.world(args[5]) : (sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst());
                    } else if (sender instanceof Player p) {
                        x = p.getLocation().getBlockX();
                        z = p.getLocation().getBlockZ();
                        w = p.getWorld();
                    } else {
                        return false;
                    }
                } catch (NumberFormatException e) {
                    return false;
                }
                if (w == null) {
                    sender.sendMessage("No such world.");
                    return true;
                }
                if (radius < 0 || radius > 64) {
                    sender.sendMessage("The radius must be 0 to 64 blocks.");
                    return true;
                }
                sender.sendMessage(rollback.start(sender, args[1], w, x, z, radius));
            }
            // Test helpers: act as if a player had placed a block or chatted.
            case "setblock" -> {
                if (args.length < 5) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                watcher.touch(b, null);
                b.setBlockData(Bukkit.createBlockData(args[4]), true);
                // Optional SNBT after the state: the block's data, sent with it next tick.
                if (args.length > 5 && !TileData.write(b, String.join(" ", java.util.Arrays.copyOfRange(args, 5, args.length))))
                    sender.sendMessage("Could not write data at " + b.getX() + " " + b.getY() + " " + b.getZ());
                sender.sendMessage("Set " + b.getX() + " " + b.getY() + " " + b.getZ() + " to " + args[4]);
            }
            // Test helpers: change a block's data as a player would (then share it), and read it.
            case "tiledata" -> {
                if (args.length < 5) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                if (!TileData.write(b, String.join(" ", java.util.Arrays.copyOfRange(args, 4, args.length)))) {
                    sender.sendMessage("Could not write data at " + b.getX() + " " + b.getY() + " " + b.getZ());
                    return true;
                }
                tiles.send(b, null);
                sender.sendMessage("Data " + b.getX() + " " + b.getY() + " " + b.getZ() + " changed");
            }
            case "getdata" -> {
                if (args.length < 4) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                sender.sendMessage("Data " + b.getX() + " " + b.getY() + " " + b.getZ() + " = " + TileData.steady(b));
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
            // Test helpers: change a sign as a player would (then share it), and read one.
            // signtext x y z front|back <line 0-3> <words...> | color front|back <dye> | glow front|back on|off | wax on|off
            case "signtext" -> {
                if (args.length < 6) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                if (!(b.getState() instanceof org.bukkit.block.Sign sg)) { sender.sendMessage("No sign at " + b.getX() + " " + b.getY() + " " + b.getZ()); return true; }
                String what = args[4];
                org.bukkit.block.sign.Side side = args[5].equalsIgnoreCase("back") ? org.bukkit.block.sign.Side.BACK : org.bukkit.block.sign.Side.FRONT;
                switch (what) {
                    case "front", "back" -> {
                        side = what.equals("back") ? org.bukkit.block.sign.Side.BACK : org.bukkit.block.sign.Side.FRONT;
                        sg.getSide(side).line(Integer.parseInt(args[5]), Component.text(String.join(" ", java.util.Arrays.copyOfRange(args, 6, args.length))));
                    }
                    case "color" -> sg.getSide(side).setColor(org.bukkit.DyeColor.valueOf(args[6].toUpperCase()));
                    case "glow" -> sg.getSide(side).setGlowingText(args[6].equals("on"));
                    case "wax" -> sg.setWaxed(args[5].equals("on"));
                    default -> { return false; }
                }
                sg.update(true, false);
                signs.send(b, null);
                sender.sendMessage("Sign " + b.getX() + " " + b.getY() + " " + b.getZ() + " changed");
            }
            case "getsign" -> {
                if (args.length < 4) return false;
                World w = sender instanceof Player p ? p.getWorld() : Bukkit.getWorlds().getFirst();
                Block b = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                if (!(b.getState() instanceof org.bukkit.block.Sign sg)) { sender.sendMessage("Sign none at " + b.getX() + " " + b.getY() + " " + b.getZ()); return true; }
                var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
                StringBuilder out = new StringBuilder("Sign");
                for (org.bukkit.block.sign.Side sd : org.bukkit.block.sign.Side.values()) {
                    var ss = sg.getSide(sd);
                    out.append(' ').append(sd.name().toLowerCase()).append("=[");
                    for (int i = 0; i < 4; i++) out.append(i == 0 ? "" : "|").append(plain.serialize(ss.line(i)));
                    out.append("] ").append(sd.name().toLowerCase()).append("_color=").append(ss.getColor()).append(' ')
                            .append(sd.name().toLowerCase()).append("_glow=").append(ss.isGlowingText());
                }
                sender.sendMessage(out.append(" waxed=").append(sg.isWaxed()).toString());
            }
            case "clashes" -> {
                List<String> lines = clashes.recent(args.length > 1 ? Integer.parseInt(args[1]) : 10);
                if (lines.isEmpty()) sender.sendMessage("No clashes.");
                lines.forEach(sender::sendMessage);
            }
            case "restore" -> {
                if (args.length < 3 || !(args[2].equals("kept") || args[2].equals("lost"))) {
                    sender.sendMessage("Usage: /dirtblock restore <clash> kept|lost");
                    return true;
                }
                String cid = args[1];
                // Both sides of a long split: the hosts vote on putting the losing version back.
                if (args[2].equals("lost") && clashes.proposal(cid) != null) return votes.command(sender, "clash", args);
                sender.sendMessage(clashes.restore(cid, args[2].equals("lost")));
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
            // Test only: testpresence <uuid> <name> on|off, as if that player had joined or left here.
            case "testpresence" -> {
                if (args.length < 4 || sender instanceof Player) return false;
                UUID u = Ids.parse(args[1]);
                if (u == null) return false;
                link.send(Envelope.newBuilder().setPresence(com.merlinlcb.dirtblock.proto.PlayerPresence.newBuilder()
                        .setPlayerId(Ids.bytes(u)).setName(args[2]).setOnline(args[3].equalsIgnoreCase("on"))).build(), true);
                sender.sendMessage("Sent presence " + args[3] + " for " + args[2]);
            }
            // Test only: testpose <uuid> <x> <y> <z> <gamemode>, as if that player stood there.
            case "testpose" -> {
                if (args.length < 6 || sender instanceof Player) return false;
                UUID u = Ids.parse(args[1]);
                if (u == null) return false;
                link.send(Envelope.newBuilder().setPose(com.merlinlcb.dirtblock.proto.PlayerPose.newBuilder()
                        .setPlayerId(Ids.bytes(u)).setDimension("minecraft:overworld")
                        .setX(Double.parseDouble(args[2])).setY(Double.parseDouble(args[3])).setZ(Double.parseDouble(args[4]))
                        .setPose("STANDING").setGameMode(args[5].toUpperCase())).build(), true);
                sender.sendMessage("Sent pose for " + args[1]);
            }
            // Test only: testaction <uuid> <action>, as if that player here swung, was hurt ("hurt:FALL") or died.
            case "testaction" -> {
                if (args.length < 3 || sender instanceof Player) return false;
                UUID u = Ids.parse(args[1]);
                if (u == null) return false;
                link.send(Envelope.newBuilder().setAction(com.merlinlcb.dirtblock.proto.PlayerAction.newBuilder()
                        .setPlayerId(Ids.bytes(u)).setAction(args[2])).build(), true);
                sender.sendMessage("Sent action " + args[2] + " for " + args[1]);
            }
            // Test only: what each mob is after.
            case "mobtargets" -> {
                if (sender instanceof Player) return false;
                int n = 0;
                for (org.bukkit.World w : getServer().getWorlds())
                    for (org.bukkit.entity.Mob m : w.getEntitiesByClass(org.bukkit.entity.Mob.class)) {
                        n++;
                        org.bukkit.entity.LivingEntity t = m.getTarget();
                        UUID who = t == null ? null : remote.playerOf(t);
                        sender.sendMessage("mobtarget " + m.getType() + " -> " + (t == null ? "none" : who != null ? "mannequin " + who : t.getType()));
                    }
                sender.sendMessage("mobtargets " + n);
            }
            // Test only: testcmd <uuid> <name> <home> <command...>, as if that player sent it from here.
            case "testcmd" -> {
                if (args.length < 5 || sender instanceof Player) return false;
                UUID u = Ids.parse(args[1]);
                if (u == null) return false;
                link.send(Envelope.newBuilder().setCommand(com.merlinlcb.dirtblock.proto.RemoteCommand.newBuilder()
                        .setCommandId(Ids.bytes(UUID.randomUUID())).setTargetHome(args[3]).setFromHome(hlc.homeId())
                        .setSenderId(Ids.bytes(u)).setSenderName(args[2])
                        .setCommand(String.join(" ", java.util.Arrays.copyOfRange(args, 4, args.length)))).build(), true);
                sender.sendMessage("Sent command to " + args[3]);
            }
            case "nightly" -> {
                sender.sendMessage(checker.startSweep());
                checker.status().forEach(sender::sendMessage);
            }
            case "dupes" -> dupes.status(args.length > 1 ? Integer.parseInt(args[1]) : 10).forEach(sender::sendMessage);
            // Test helpers for containers: fill one as a player would, move items between two, show one.
            case "fill" -> {
                if (args.length < 6) return false;
                Block b = Bukkit.getWorlds().getFirst().getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                org.bukkit.Material mat = org.bukkit.Material.matchMaterial(args[4]);
                org.bukkit.inventory.Inventory inv = SharedContainers.inventory(b);
                if (mat == null || inv == null) return false;
                containers.capture(b, "test");
                var left = inv.addItem(new org.bukkit.inventory.ItemStack(mat, Integer.parseInt(args[5])));
                sender.sendMessage("Filled; " + left.values().stream().mapToInt(org.bukkit.inventory.ItemStack::getAmount).sum() + " did not fit");
            }
            case "move" -> {
                if (args.length < 8) return false;
                World w = Bukkit.getWorlds().getFirst();
                Block a = w.getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                Block z = w.getBlockAt(Integer.parseInt(args[4]), Integer.parseInt(args[5]), Integer.parseInt(args[6]));
                sender.sendMessage(containers.move(a, z, Integer.parseInt(args[7])));
            }
            // Test helpers: ptake x y z <uuid> <n> (an offline player takes from a container); savecount <uuid> <item>.
            case "ptake" -> {
                if (args.length < 6) return false;
                Block a = Bukkit.getWorlds().getFirst().getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                sender.sendMessage(containers.playerTake(a, UUID.fromString(args[4]), Integer.parseInt(args[5])));
            }
            case "savecount" -> {
                if (args.length < 3) return false;
                org.bukkit.Material mat = org.bukkit.Material.matchMaterial(args[2]);
                if (mat == null) return false;
                sender.sendMessage("Save holds " + saves.countInSave(UUID.fromString(args[1]), mat) + " " + mat.getKey().getKey());
            }
            // Test helper: how many of an item the loaded world holds, in containers and on the ground.
            case "count" -> {
                if (args.length < 2) return false;
                org.bukkit.Material mat = org.bukkit.Material.matchMaterial(args[1]);
                if (mat == null) return false;
                World w = Bukkit.getWorlds().getFirst();
                long inBoxes = 0, onGround = 0, drops = 0;
                for (org.bukkit.Chunk ch : w.getLoadedChunks()) {
                    for (org.bukkit.block.BlockState st : ch.getTileEntities(false)) {
                        org.bukkit.inventory.Inventory inv = SharedContainers.inventory(st.getBlock());
                        if (inv == null) continue;
                        for (org.bukkit.inventory.ItemStack s : inv.getContents()) if (s != null && s.getType() == mat) inBoxes += s.getAmount();
                    }
                }
                for (org.bukkit.entity.Item it : w.getEntitiesByClass(org.bukkit.entity.Item.class)) {
                    if (it.getItemStack().getType() == mat) { onGround += it.getItemStack().getAmount(); drops++; }
                }
                sender.sendMessage("COUNT " + mat.getKey().getKey() + " " + (inBoxes + onGround) + " containers=" + inBoxes + " ground=" + onGround + " drops=" + drops);
            }
            case "chest" -> {
                if (args.length < 4) return false;
                Block b = Bukkit.getWorlds().getFirst().getBlockAt(Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
                sender.sendMessage("CHEST " + b.getX() + " " + b.getY() + " " + b.getZ() + " " + SharedContainers.dump(b));
            }
            case "run" -> {
                if (!sender.isOp()) {
                    sender.sendMessage(Component.text("Only ops can run commands at other homes.", net.kyori.adventure.text.format.NamedTextColor.RED));
                } else if (args.length < 3) {
                    sender.sendMessage(Component.text("Usage: /dirtblock run <home> <command...>", net.kyori.adventure.text.format.NamedTextColor.GRAY));
                } else {
                    String cmd = String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length));
                    commands.send(sender, args[1], cmd.startsWith("/") ? cmd.substring(1) : cmd);
                }
            }
            case "say" -> {
                String text = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
                UUID id = sender instanceof Player p ? p.getUniqueId() : null;
                watcher.sendChat(id, sender.getName(), text);
                getServer().sendMessage(Component.text("<" + sender.getName() + "> " + text));
            }
            // Stage 5 test helpers.
            case "anchor" -> {
                // anchor <name> <x> <y> <z> | anchor <name> remove: a stand-in player for choosing runners
                org.bukkit.World w = Bukkit.getWorlds().getFirst();
                org.bukkit.Location at = args.length >= 5 ? new org.bukkit.Location(w, Double.parseDouble(args[2]),
                        Double.parseDouble(args[3]), Double.parseDouble(args[4])) : null;
                sender.sendMessage(runners.anchor(args[1], at));
            }
            case "runner" -> {
                org.bukkit.World w = Bukkit.getWorlds().getFirst();
                runners.status(new Runners.Key(w, Integer.parseInt(args[1]), Integer.parseInt(args[2])))
                        .forEach(sender::sendMessage);
            }
            case "complete" -> { // complete <words...>: what Tab offers for the last word ("_" stands for an empty one). For tests.
                String[] w = java.util.Arrays.copyOfRange(args, 1, args.length);
                if (w.length > 0 && w[w.length - 1].equals("_")) w[w.length - 1] = "";
                List<String> o = onTabComplete(sender, command, label, w);
                sender.sendMessage("Tab offers: " + (o == null ? "(player names)" : String.join(",", o)));
            }
            case "mobs" -> mobs.list().forEach(sender::sendMessage);
            case "tabtest" -> sender.sendMessage(remote.tabTest());
            // Test helper: act as if a player here changed every shared entity of a type.
            case "touch" -> {
                int n = 0;
                for (org.bukkit.World w : Bukkit.getWorlds()) {
                    for (org.bukkit.entity.Entity e : w.getEntities()) {
                        if (SharedMobs.synced(e) && e.getType().getKey().getKey().equals(args[1])) { mobs.changed(e); n++; }
                    }
                }
                sender.sendMessage("Touched " + n);
            }
            case "perf" -> sender.sendMessage(perf.report(link.inbound.size()));
            // Test helper: one hash of every block in a box, to compare homes quickly.
            case "hash" -> {
                if (args.length < 7) return false;
                World w = Bukkit.getWorlds().getFirst();
                int[] v = new int[6];
                for (int i = 0; i < 6; i++) v[i] = Integer.parseInt(args[i + 1]);
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                int solid = 0;
                StringBuilder dump = args.length > 7 ? new StringBuilder() : null; // optional file name
                for (int x = v[0]; x <= v[3]; x++) for (int y = v[1]; y <= v[4]; y++) for (int z = v[2]; z <= v[5]; z++) {
                    Block b = w.getBlockAt(x, y, z);
                    if (!b.getType().isAir()) solid++;
                    String data = b.getBlockData().getAsString();
                    crc.update(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    if (dump != null) dump.append(x).append(' ').append(y).append(' ').append(z).append(' ').append(data).append('\n');
                }
                if (dump != null) {
                    try {
                        java.nio.file.Files.writeString(getDataFolder().toPath().resolve(args[7].replaceAll("[^A-Za-z0-9._-]", "")), dump);
                    } catch (java.io.IOException e) {
                        sender.sendMessage("dump failed: " + e.getMessage());
                    }
                }
                sender.sendMessage("HASH " + Long.toHexString(crc.getValue()) + " solid=" + solid);
            }
            case "hit" -> sender.sendMessage(combat.testHit(java.util.UUID.fromString(args[1]), Float.parseFloat(args[2])));
            case "propose", "vote", "plugins", "invite", "join", "unhost", "hosts", "maintenance", "netcut",
                 "claim", "unclaim", "areas", "accept", "decline", "homeof", "testjoin", "testmove", "compact", "snapshot", "rejoin" -> { return votes.command(sender, sub, args); }
            // Test helper: could this player (uuid, or "none" for the world itself) change this block?
            case "cando" -> {
                if (args.length < 5) return false;
                World w = args.length > 5 ? Ids.world(args[5]) : Bukkit.getWorlds().getFirst();
                UUID who = args[1].equals("none") ? null : Ids.parse(args[1]);
                boolean ok = protect.canChange(who, new org.bukkit.Location(w, Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4])));
                sender.sendMessage("CANDO " + (ok ? "yes" : "no"));
            }
            case "wallpath" -> { // wallpath <uuid> x1 z1 x2 z2: would a move along this line be stopped at a wall?
                if (args.length < 6) return false;
                World w = Bukkit.getWorlds().getFirst();
                double y = -60;
                boolean hit = protect.walledAlong(new org.bukkit.Location(w, Double.parseDouble(args[2]), y, Double.parseDouble(args[3])),
                        new org.bukkit.Location(w, Double.parseDouble(args[4]), y, Double.parseDouble(args[5])), Ids.parse(args[1]));
                sender.sendMessage("WALLPATH " + (hit ? "yes" : "no"));
            }
            default -> { return false; }
        }
        return true;
    }
}
