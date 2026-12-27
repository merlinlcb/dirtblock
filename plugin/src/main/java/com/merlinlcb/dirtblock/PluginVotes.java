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
    }

    /** The link came back (the sync service restarted): say ready again. */
    void linkUp() {
        if (loaded) sendReady();
    }

    private void sendReady() {
        plugin.link().send(Envelope.newBuilder().setRequest(PluginRequest.newBuilder().setKind("ready")).build(), true); // never spooled for a later start
    }

    void receive(PluginNotice n) {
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
            default -> { return false; }
        }
        int id = nextId++;
        askers.put(id, sender);
        if (askers.size() > 200) askers.remove(id - 200);
        r.setRequestId(id);
        plugin.link().send(Envelope.newBuilder().setRequest(r).build(), true);
        return true;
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
}
