package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.PluginNotice;
import com.merlinlcb.dirtblock.proto.PluginRequest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/**
 * Plugin proposals and votes, from the game side. The sync service keeps the votes, signs them for
 * this home, fetches files and installs approved plugins; this class turns commands into requests
 * and shows what comes back.
 * <ul>
 * <li>{@code /dirtblock propose <file.jar> [noshare]}: the jar must be in plugins/Dirtblock/propose/</li>
 * <li>{@code /dirtblock propose remove <name>}</li>
 * <li>{@code /dirtblock vote <id> yes|no}</li>
 * <li>{@code /dirtblock plugins [retry <id>]}</li>
 * </ul>
 * Only opped players vote. From the console, add {@code as <player>} naming an opped player.
 */
final class PluginVotes implements Listener {
    private final DirtblockPlugin plugin;
    private final Path proposeDir;
    private final Map<Integer, CommandSender> askers = new HashMap<>();
    private int nextId = 1;
    private boolean loaded;
    /** Votes still open, as "<short id> <what it is>", refreshed from the sync service every few seconds. */
    private static final int OPEN_ID = Integer.MAX_VALUE;
    private volatile java.util.List<String> openVotes = java.util.List.of();

    PluginVotes(DirtblockPlugin plugin) {
        this.plugin = plugin;
        this.proposeDir = plugin.getDataFolder().toPath().resolve("propose");
        try {
            Files.createDirectories(proposeDir);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not make " + proposeDir + ": " + e);
        }
    }

    /** Every plugin is enabled and the worlds are loaded: tell the sync service this start worked. */
    @EventHandler
    public void onLoad(ServerLoadEvent e) {
        loaded = true;
        sendReady();
        plugin.snapshots().startedUp();
    }

    /** The link came back (the sync service restarted): say ready again. */
    void linkUp() {
        if (loaded) sendReady();
    }

    private void sendReady() {
        plugin.link().send(Envelope.newBuilder().setRequest(PluginRequest.newBuilder().setKind("ready").setVersion(Bukkit.getMinecraftVersion()).setPath(plugin.jarPath())).build(), true); // never spooled for a later start
        // This server's ops: the first time, they start this home's part of the shared op list.
        PluginRequest.Builder seed = PluginRequest.newBuilder().setKind("opseed");
        for (OfflinePlayer op : Bukkit.getOperators()) seed.addOps(opEntry(op.getUniqueId(), op.getName()));
        plugin.link().send(Envelope.newBuilder().setRequest(seed).build(), true);
        // And its whitelist: the first time, it joins the shared whitelist.
        PluginRequest.Builder wl = PluginRequest.newBuilder().setKind("wlseed");
        for (OfflinePlayer p : Bukkit.getWhitelistedPlayers()) wl.addOps(opEntry(p.getUniqueId(), p.getName()));
        plugin.link().send(Envelope.newBuilder().setRequest(wl).build(), true);
        // And its bans, game rules, difficulty and border: the first time, they join the shared settings.
        plugin.link().send(Envelope.newBuilder().setRequest(plugin.settings().seed()).build(), true);
    }

    /** The sync service keeps the shared whitelist; until it has sent one, /whitelist works as usual. */
    private volatile boolean sharedWhitelist;

    /** The shared whitelist as last sent, by player. */
    private volatile java.util.Map<UUID, com.merlinlcb.dirtblock.proto.OpEntry> sharedWl = java.util.Map.of();

    /** Make this server's whitelist match the shared one. */
    private void applyWhitelist(java.util.List<com.merlinlcb.dirtblock.proto.OpEntry> list) {
        sharedWhitelist = true;
        java.util.Map<UUID, com.merlinlcb.dirtblock.proto.OpEntry> want = new java.util.HashMap<>();
        for (com.merlinlcb.dirtblock.proto.OpEntry e : list) want.put(Ids.uuid(e.getPlayerUuid()), e);
        sharedWl = want;
        java.util.Set<UUID> have = new java.util.HashSet<>();
        for (OfflinePlayer p : java.util.List.copyOf(Bukkit.getWhitelistedPlayers())) {
            have.add(p.getUniqueId());
            if (!want.containsKey(p.getUniqueId())) {
                p.setWhitelisted(false);
                plugin.getLogger().info("Shared whitelist: " + p.getName() + " is off the shared whitelist");
            }
        }
        for (var e : want.entrySet()) {
            if (have.contains(e.getKey())) continue;
            OfflinePlayer p = Bukkit.getOfflinePlayer(e.getKey());
            String name = e.getValue().getPlayerName();
            if (p.getName() == null && name.matches("[A-Za-z0-9_]{1,16}")) {
                // Never seen here: the game's own command looks the name up and keeps it in whitelist.json.
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "whitelist add " + name);
            }
            if (!Bukkit.getOfflinePlayer(e.getKey()).isWhitelisted()) Bukkit.getOfflinePlayer(e.getKey()).setWhitelisted(true);
            plugin.getLogger().info("Shared whitelist: " + e.getValue().getPlayerName() + " is on the shared whitelist");
        }
    }

    /**
     * /whitelist add|remove with a shared whitelist: the game runs it here as usual (it looks the
     * player up), then what changed goes to every home. True if the whitelist is shared.
     */
    boolean whitelistCommand(CommandSender sender, String[] w) {
        if (!sharedWhitelist || w.length < 3) return false;
        String sub = w[1].toLowerCase(java.util.Locale.ROOT);
        if (!sub.equals("add") && !sub.equals("remove")) return false;
        // After the game has run it; a lookup of a new name can take a moment.
        for (long t : new long[] {1, 40}) Bukkit.getScheduler().runTaskLater(plugin, () -> shareWhitelist(sender), t);
        return true;
    }

    /** Send how this server's whitelist differs from the shared one. */
    private void shareWhitelist(CommandSender sender) {
        java.util.Map<UUID, com.merlinlcb.dirtblock.proto.OpEntry> was = sharedWl;
        PluginRequest.Builder r = PluginRequest.newBuilder().setKind("whitelist");
        java.util.Set<UUID> have = new java.util.HashSet<>();
        for (OfflinePlayer p : Bukkit.getWhitelistedPlayers()) {
            have.add(p.getUniqueId());
            if (!was.containsKey(p.getUniqueId())) r.addOps(opEntry(p.getUniqueId(), p.getName()));
        }
        for (var e : was.entrySet()) if (!have.contains(e.getKey())) r.addRemoved(e.getValue());
        if (r.getOpsCount() == 0 && r.getRemovedCount() == 0) return;
        if (!plugin.link().connected()) {
            sender.sendMessage(Component.text("The sync service is not connected: this changed the whitelist here only, and the shared one puts it back.", NamedTextColor.RED));
            return;
        }
        // Counted as sent: the second check must not send it again.
        java.util.Map<UUID, com.merlinlcb.dirtblock.proto.OpEntry> next = new java.util.HashMap<>(was);
        for (var e : r.getOpsList()) next.put(Ids.uuid(e.getPlayerUuid()), e);
        for (var e : r.getRemovedList()) next.remove(Ids.uuid(e.getPlayerUuid()));
        sharedWl = next;
        if (sender instanceof Player p) setPlayer(r, p);
        send(sender, r);
    }

    /** The sync service keeps the shared op list; until it has sent one, /op works as usual. */
    private volatile boolean sharedOps;

    boolean sharedOps() { return sharedOps; }

    /** The shared op list as last sent: names of ops who never played here. */
    private volatile java.util.List<com.merlinlcb.dirtblock.proto.OpEntry> shared = java.util.List.of();

    private static com.merlinlcb.dirtblock.proto.OpEntry opEntry(UUID u, String name) {
        return com.merlinlcb.dirtblock.proto.OpEntry.newBuilder().setPlayerUuid(Ids.bytes(u)).setPlayerName(name == null ? u.toString() : name).build();
    }

    /** Make this server's ops match the shared list. An empty list changes nothing. */
    private void applyOps(java.util.List<com.merlinlcb.dirtblock.proto.OpEntry> list) {
        if (list.isEmpty()) return;
        sharedOps = true;
        shared = java.util.List.copyOf(list);
        java.util.Set<UUID> want = new java.util.HashSet<>();
        for (com.merlinlcb.dirtblock.proto.OpEntry e : list) {
            UUID u = Ids.uuid(e.getPlayerUuid());
            want.add(u);
            OfflinePlayer p = Bukkit.getOfflinePlayer(u);
            if (!p.isOp()) {
                p.setOp(true);
                plugin.getLogger().info("Shared ops: " + e.getPlayerName() + " is an op (voted in, or an op at " + e.getHomeId() + ")");
            }
        }
        for (OfflinePlayer op : java.util.List.copyOf(Bukkit.getOperators())) {
            if (!want.contains(op.getUniqueId())) {
                op.setOp(false);
                plugin.getLogger().info("Shared ops: " + op.getName() + " is not on the shared op list; op taken away");
            }
        }
    }

    /**
     * /op or /deop: with shared ops, a request to the other ops instead. True if handled.
     * From a player (an op) it counts as their yes vote; the console only asks.
     */
    boolean opCommand(CommandSender sender, String label, String[] w) {
        if (!sharedOps || !(label.equals("op") || label.equals("deop"))) return false;
        if (w.length < 2) return false; // let the game show its usage
        if (!plugin.link().connected()) {
            sender.sendMessage(Component.text("Ops are shared between homes, and the sync service is not connected; try again when it is.", NamedTextColor.RED));
            return true;
        }
        String name = w[1];
        UUID u = null;
        String shown = name;
        Player here = Bukkit.getPlayerExact(name);
        if (here != null) {
            u = here.getUniqueId();
            shown = here.getName();
        } else if (plugin.remote().byName(name) != null) {
            u = plugin.remote().byName(name);
            shown = plugin.remote().nameOf(u);
        } else {
            OfflinePlayer p = findPlayer(name);
            if (p != null) {
                u = p.getUniqueId();
                if (p.getName() != null) shown = p.getName();
            }
        }
        if (u == null) {
            for (com.merlinlcb.dirtblock.proto.OpEntry e : shared) {
                if (e.getPlayerName().equalsIgnoreCase(name)) {
                    u = Ids.uuid(e.getPlayerUuid());
                    shown = e.getPlayerName();
                }
            }
        }
        if (u == null) {
            sender.sendMessage(Component.text("No player called " + name + " has played at any home yet.", NamedTextColor.RED));
            return true;
        }
        PluginRequest.Builder r = PluginRequest.newBuilder().setKind("op").setFlag(label.equals("op")).addOps(opEntry(u, shown));
        if (sender instanceof Player p) setPlayer(r, p);
        send(sender, r);
        return true;
    }

    /** Ask the sync service which votes are open, for tab completion (the answer comes as a notice). */
    void askOpen() {
        if (plugin.link().connected()) {
            // Its own request id: a sync service too old to know "open" answers that id, not every op.
            plugin.link().send(Envelope.newBuilder().setRequest(PluginRequest.newBuilder().setKind("open").setRequestId(OPEN_ID)).build(), true);
        }
    }

    /** The short ids of the open votes, for tab completion. */
    java.util.List<String> openIds() {
        return openVotes.stream().map(v -> v.split(" ", 2)[0]).toList();
    }

    void receive(PluginNotice n) {
        if (n.getRestartInSecs() > 0) {
            restartForUpdate(n.getRestartInSecs());
            return;
        }
        if (n.getOpenAnswer()) {
            openVotes = java.util.List.copyOf(n.getOpenVotesList());
            return;
        }
        if (n.getOpsAnswer()) {
            applyOps(n.getOpsList());
            return;
        }
        if (n.getWhitelistAnswer()) {
            applyWhitelist(n.getWhitelistList());
            return;
        }
        if (n.getSettingsAnswer()) {
            plugin.settings().apply(n.getSettingsList());
            return;
        }
        if (n.getRequestId() == 0 && !n.getLinesList().isEmpty()) askOpen(); // a new proposal or vote: refresh soon
        for (com.merlinlcb.dirtblock.proto.ClashProposal p : n.getRestoreList()) plugin.clashes().approved(p);
        if (n.getRequestId() == OPEN_ID) return; // an old sync service that does not know "open"
        CommandSender to = n.getRequestId() == 0 ? null : askers.remove(n.getRequestId());
        for (String line : n.getLinesList()) {
            Component c = Component.text("[Dirtblock] " + line, NamedTextColor.GOLD);
            if (line.startsWith("Join code: ")) {
                String cmd = line.substring("Join code: ".length());
                c = c.clickEvent(ClickEvent.copyToClipboard(cmd))
                        .hoverEvent(HoverEvent.showText(Component.text("Click to copy the join command")));
            }
            if (to != null) {
                to.sendMessage(c);
            } else if (n.getRequestId() == 0) {
                plugin.getLogger().info("[plugins] " + line);
                for (Player p : Bukkit.getOnlinePlayers()) if (p.isOp()) p.sendMessage(c);
            }
        }
    }

    /** Handles the plugin commands; false if the arguments are wrong. */
    boolean command(CommandSender sender, String sub, String[] args) {
        if (!sender.isOp() && !(sender instanceof ConsoleCommandSender)) {
            sender.sendMessage("Only ops can use the plugin and host commands.");
            return true;
        }
        if (!plugin.link().connected()) {
            sender.sendMessage("The sync service is not connected; try again when it is.");
            return true;
        }
        // Strip a trailing "as <player>" (console only)
        OfflinePlayer voter = sender instanceof Player p ? p : null;
        int n = args.length;
        if (n >= 3 && args[n - 2].equalsIgnoreCase("as")) {
            if (sender instanceof Player) {
                sender.sendMessage("Players vote as themselves.");
                return true;
            }
            voter = findPlayer(args[n - 1]);
            if (voter == null) {
                sender.sendMessage("No player called " + args[n - 1] + " has played here.");
                return true;
            }
            n -= 2;
        }
        PluginRequest.Builder r = PluginRequest.newBuilder();
        switch (sub) {
            case "plugins" -> {
                if (n >= 3 && args[1].equalsIgnoreCase("retry")) {
                    r.setKind("retry").setArg(args[2]);
                } else {
                    r.setKind("list");
                }
            }
            case "propose" -> {
                if (n < 2) return false;
                if (!checkVoter(sender, voter)) return true;
                if (args[1].equalsIgnoreCase("remove")) {
                    if (n < 3) return false;
                    r.setKind("propose").setRemove(true).setName(args[2]);
                } else {
                    Path jar = proposeDir.resolve(args[1]).normalize();
                    if (!jar.startsWith(proposeDir) || !Files.isRegularFile(jar)) {
                        sender.sendMessage("Put the jar in " + proposeDir + " first, then name it here.");
                        return true;
                    }
                    String[] nameVersion = readPluginYml(jar);
                    if (nameVersion == null) {
                        sender.sendMessage(args[1] + " has no plugin.yml or paper-plugin.yml with a name; is it a plugin?");
                        return true;
                    }
                    if (nameVersion[0].equalsIgnoreCase(plugin.getName())) {
                        sender.sendMessage("Dirtblock itself is not installed by vote.");
                        return true;
                    }
                    r.setKind("propose").setPath(jar.toAbsolutePath().toString()).setName(nameVersion[0])
                            .setVersion(nameVersion[1]).setFlag(n > 2 && args[2].equalsIgnoreCase("noshare"));
                }
                setPlayer(r, voter);
            }
            case "vote" -> {
                if (n < 3) return false;
                boolean yes = args[2].equalsIgnoreCase("yes");
                if (!yes && !args[2].equalsIgnoreCase("no")) return false;
                if (!checkVoter(sender, voter)) return true;
                r.setKind("vote").setArg(args[1]).setFlag(yes);
                setPlayer(r, voter);
            }
            case "invite" -> {
                if (!checkVoter(sender, voter)) return true;
                r.setKind("invite");
                setPlayer(r, voter);
            }
            case "unhost" -> {
                if (n < 2) return false;
                if (!checkVoter(sender, voter)) return true;
                r.setKind("unhost").setArg(args[1]);
                setPlayer(r, voter);
            }
            case "join" -> {
                if (n < 2) return false;
                // The code may be pasted with spaces or dashes in it.
                r.setKind("join").setArg(String.join("", java.util.Arrays.copyOfRange(args, 1, n)));
            }
            case "hosts" -> r.setKind("hosts");
            case "claim" -> {
                // claim <radius> (a player: around where they stand) | claim <radius> <x> <z> [world] (console)
                if (n < 2) return false;
                int radius, x, z;
                org.bukkit.World w;
                try {
                    radius = Integer.parseInt(args[1]);
                    if (sender instanceof Player p) {
                        x = p.getLocation().getBlockX();
                        z = p.getLocation().getBlockZ();
                        w = p.getWorld();
                    } else {
                        if (n < 4) return false;
                        x = Integer.parseInt(args[2]);
                        z = Integer.parseInt(args[3]);
                        w = n > 4 ? Ids.world(args[4]) : Bukkit.getWorlds().getFirst();
                    }
                } catch (NumberFormatException e) {
                    return false;
                }
                if (w == null) {
                    sender.sendMessage("No such world.");
                    return true;
                }
                if (radius < 1 || radius > MAX_RADIUS) {
                    sender.sendMessage("The radius must be 1 to " + MAX_RADIUS + " blocks.");
                    return true;
                }
                r.setKind("claim").setArg(Ids.dimension(w) + " " + (x - radius) + " " + (z - radius) + " " + (x + radius) + " " + (z + radius));
                if (voter != null) setPlayer(r, voter);
            }
            case "unclaim" -> r.setKind("unclaim");
            case "areas" -> r.setKind("areas");
            case "compact" -> r.setKind("compact");
            case "snapshot" -> r.setKind("snapshot");
            case "rejoin" -> {
                // Throws away this home's world for another home's copy: the console only.
                if (sender instanceof Player) {
                    sender.sendMessage("Only the server console can do that: it replaces this home's world with another home's.");
                    return true;
                }
                if (n < 2 || !args[1].equals("confirm")) {
                    sender.sendMessage("dirtblock rejoin confirm: replace this world with a copy from a linked home at the next restart. Player changes made here are kept; the terrain becomes theirs.");
                    return true;
                }
                r.setKind("rejoin");
            }
            case "accept", "decline" -> {
                if (n < 2) return false;
                r.setKind(sub).setArg(args[1]);
            }
            case "homeof" -> {
                if (n < 2) return false;
                OfflinePlayer who = findPlayer(args[1]);
                if (who == null) {
                    sender.sendMessage("No player called " + args[1] + " has played here.");
                    return true;
                }
                r.setKind("homeof");
                setPlayer(r, who);
            }
            case "testjoin" -> {
                // Test only: testjoin <uuid> <name>, as if that player had just joined for the first time.
                if (n < 3 || sender instanceof Player) return false;
                r.setKind("testjoin").setArg(args[1]).setName(args[2]);
            }
            case "testmove" -> {
                // Test only: testmove <uuid> <name> [home], as if that player had confirmed /reregister.
                if (n < 3 || sender instanceof Player) return false;
                UUID u = Ids.parse(args[1]);
                if (u == null) return false;
                r.setKind("reregister").setPlayerUuid(Ids.bytes(u)).setPlayerName(args[2]).setArg(n > 3 ? args[3] : "");
            }
            case "clash" -> {
                // restore <n> lost [as <player>], for a long-split clash: propose it for the hosts to vote on.
                if (!checkVoter(sender, voter)) return true;
                com.merlinlcb.dirtblock.proto.ClashProposal p = plugin.clashes().proposal(args[1]);
                if (p == null) return false;
                r.setKind("clash").setClash(p);
                setPlayer(r, voter);
            }
            case "maintenance" -> r.setKind("maintenance");
            case "netcut" -> {
                // Test only (the sync service needs test_hooks = true): cut or restore links to other homes.
                if (n < 2 || sender instanceof Player) return false;
                r.setKind("netcut").setFlag(args[1].equalsIgnoreCase("on")).setArg(n > 2 ? args[2] : "");
            }
            default -> { return false; }
        }
        send(sender, r);
        return true;
    }

    static final int MAX_RADIUS = 128;

    /**
     * {@code /reregister [home] [confirm]}: move the player's home to this server or the named one.
     * The first call shows the old and new home; adding "confirm" asks the new home's host.
     */
    boolean reregister(CommandSender sender, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Players move their own home; for tests use /dirtblock testmove.");
            return true;
        }
        if (!plugin.link().connected()) {
            sender.sendMessage("The sync service is not connected; try again when it is.");
            return true;
        }
        boolean confirm = args.length > 0 && args[args.length - 1].equalsIgnoreCase("confirm");
        int n = confirm ? args.length - 1 : args.length;
        if (n > 1) return false;
        Protect protect = plugin.protect();
        String to = n == 1 ? args[0] : protect.selfHome();
        String from = protect.homeOf(p.getUniqueId());
        if (to.equals(from)) {
            p.sendMessage(Component.text("Your home is " + to + " already.", NamedTextColor.GOLD));
            return true;
        }
        if (!confirm) {
            String again = "/reregister " + (n == 1 ? args[0] + " " : "") + "confirm";
            p.sendMessage(Component.text("Your home now: " + (from == null ? "none" : from) + ". New home: " + to + ".", NamedTextColor.GOLD));
            p.sendMessage(Component.text("You would get into " + to + "'s protected area" + (from == null ? "" : " and lose access to " + from + "'s")
                    + ". Your inventory, position and builds stay as they are.", NamedTextColor.GOLD));
            p.sendMessage(Component.text("[Click to confirm: " + again + "]", NamedTextColor.GREEN)
                    .clickEvent(ClickEvent.runCommand(again)).hoverEvent(HoverEvent.showText(Component.text("Ask " + to + "'s host to take you"))));
            return true;
        }
        PluginRequest.Builder r = PluginRequest.newBuilder().setKind("reregister").setArg(n == 1 ? args[0] : "");
        setPlayer(r, p);
        send(sender, r);
        return true;
    }

    /** Send a request for this sender (as a player, if one), whose answer goes back to them. */
    void ask(CommandSender sender, PluginRequest.Builder r) {
        if (sender instanceof Player p) setPlayer(r, p);
        send(sender, r);
    }

    private void send(CommandSender sender, PluginRequest.Builder r) {
        int id = nextId++;
        askers.put(id, sender);
        if (askers.size() > 200) askers.remove(id - 200);
        r.setRequestId(id);
        plugin.link().send(Envelope.newBuilder().setRequest(r).build(), true);
    }

    private static boolean checkVoter(CommandSender sender, OfflinePlayer voter) {
        if (voter == null) {
            sender.sendMessage("From the console, add: as <opped player>");
            return false;
        }
        if (!voter.isOp()) {
            sender.sendMessage((voter.getName() == null ? "That player" : voter.getName()) + " is not an op; only ops vote.");
            return false;
        }
        return true;
    }

    private static void setPlayer(PluginRequest.Builder r, OfflinePlayer p) {
        UUID u = p.getUniqueId();
        r.setPlayerUuid(Ids.bytes(u));
        r.setPlayerName(p.getName() == null ? u.toString() : p.getName());
    }

    private static OfflinePlayer findPlayer(String nameOrId) {
        try {
            return Bukkit.getOfflinePlayer(UUID.fromString(nameOrId));
        } catch (IllegalArgumentException ignored) {
        }
        Player online = Bukkit.getPlayerExact(nameOrId);
        if (online != null) return online;
        OfflinePlayer p = Bukkit.getOfflinePlayerIfCached(nameOrId);
        if (p != null) return p;
        for (OfflinePlayer op : Bukkit.getOperators()) {
            if (nameOrId.equalsIgnoreCase(op.getName())) return op;
        }
        return null;
    }

    /** The plugin's name and version, from paper-plugin.yml or plugin.yml in the jar. */
    static String[] readPluginYml(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            ZipEntry e = jf.getEntry("paper-plugin.yml");
            if (e == null) e = jf.getEntry("plugin.yml");
            if (e == null) return null;
            String name = null, version = "";
            try (InputStream in = jf.getInputStream(e)) {
                for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                    if (line.startsWith("name:")) name = unquote(line.substring(5));
                    else if (line.startsWith("version:")) version = unquote(line.substring(8));
                }
            }
            return name == null || name.isEmpty() ? null : new String[]{name, version};
        } catch (IOException ex) {
            return null;
        }
    }

    private static String unquote(String s) {
        s = s.trim();
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            s = s.substring(1, s.length() - 1);
        }
        return s;
    }

    private boolean restarting;

    /** The sync service has a checked update ready: restart now if nobody is on, else warn and count down. */
    private void restartForUpdate(int secs) {
        if (restarting) return;
        restarting = true;
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            plugin.getLogger().info("Dirtblock update ready and nobody is on: restarting now.");
            Bukkit.getScheduler().runTaskLater(plugin, Bukkit::shutdown, 20L);
            return;
        }
        final int[] left = {secs};
        warnRestart(left[0]);
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            left[0]--;
            if (left[0] <= 0 || Bukkit.getOnlinePlayers().isEmpty()) {
                task.cancel();
                Bukkit.broadcast(Component.text("[Dirtblock] Restarting for the update now.", NamedTextColor.GOLD));
                Bukkit.shutdown();
                return;
            }
            if (left[0] == 60 || left[0] == 10) warnRestart(left[0]);
        }, 20L, 20L);
    }

    private static void warnRestart(int secs) {
        String when = secs >= 60 ? (secs / 60) + (secs >= 120 ? " minutes" : " minute") : secs + " seconds";
        Bukkit.broadcast(Component.text("[Dirtblock] An update is ready: this server restarts in " + when + ".", NamedTextColor.GOLD));
    }
}
