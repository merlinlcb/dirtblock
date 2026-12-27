package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.CommandReply;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.RemoteCommand;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.ServerCommandEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Ops' commands on players at other homes. A command that names a player playing at another home
 * (/gamemode creative Saia, /kill Saia, /op Saia) is not run here: it goes to that player's home,
 * which runs it and sends back what it printed. /dirtblock run <home> <command> sends any command.
 * The other home runs it only if the sender is an op there too, so being op at one home gives no
 * power at another. /tp <player at another home> just moves you to where they stand. /kick
 * runs here too. The whitelist, bans, game rules, difficulty, world border and spawn are shared
 * (PluginVotes, SharedSettings): changed here, they change at every home. /op and /deop are votes among all ops instead (PluginVotes).
 */
final class RemoteCommands implements Listener {
    /** Commands this home always handles itself. */
    private static final Set<String> LOCAL = Set.of("dirtblock", "db", "reregister", "msg", "tell", "w", "me", "say", "list", "whisper", "teammsg", "tm");

    /** Who may play and with what rights: run here as usual, and also at the player's home. */
    private static final Set<String> ACCESS = Set.of("whitelist", "ban", "pardon", "kick"); // whitelist and bans: when not shared yet

    private final DirtblockPlugin plugin;

    RemoteCommands(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent e) {
        if (!e.getPlayer().isOp()) return;
        if (route(e.getPlayer(), e.getMessage().substring(1))) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onConsoleCommand(ServerCommandEvent e) {
        if (!(e.getSender() instanceof org.bukkit.command.ConsoleCommandSender)) return; // not command blocks
        String cmd = e.getCommand().startsWith("/") ? e.getCommand().substring(1) : e.getCommand();
        if (route(e.getSender(), cmd)) e.setCancelled(true);
    }

    /** True if the command was for a player at another home and was handled (sent or teleported). */
    private boolean route(CommandSender sender, String cmd) {
        String[] w = cmd.trim().split("\\s+");
        String label = w[0].toLowerCase(Locale.ROOT);
        if (label.contains(":")) label = label.substring(label.indexOf(':') + 1);
        if (plugin.votes().opCommand(sender, label, w)) return true; // ops are shared: a vote
        if (label.equals("whitelist") && plugin.votes().whitelistCommand(sender, w)) return false; // shared: run here, then sent everywhere
        if (plugin.settings().command(sender, label)) return false; // bans, game rules, ...: the same
        if (w.length < 2) return false;
        if (LOCAL.contains(label)) return false;
        RemotePlayers remote = plugin.remote();
        UUID target = null;
        for (int i = 1; i < w.length; i++) {
            if (Bukkit.getPlayerExact(w[i]) != null) continue; // Someone playing here: run it here.
            UUID id = remote.byName(w[i]);
            if (id != null) {
                target = id;
                break;
            }
        }
        if (target == null) return false;
        boolean tp = label.equals("tp") || label.equals("teleport") || label.equals("tpo");
        if (tp && w.length == 2 && sender instanceof Player p) {
            // The world is shared: walk over to where they stand instead.
            Location at = remote.where(target);
            if (at == null) return false;
            p.teleport(at, PlayerTeleportEvent.TeleportCause.COMMAND);
            p.sendMessage(Component.text("Teleported to " + remote.nameOf(target) + " (playing at " + remote.homeOf(target) + ")", NamedTextColor.GRAY));
            return true;
        }
        if (tp) {
            // Players here are not there: name their spot instead (/tp Saia Merlin -> /tp Saia x y z).
            for (int i = 1; i < w.length; i++) {
                Player here = Bukkit.getPlayerExact(w[i]);
                if (here == null) continue;
                Location l = here.getLocation();
                w[i] = String.format(Locale.ROOT, "%.2f %.2f %.2f", l.getX(), l.getY(), l.getZ());
            }
        }
        send(sender, remote.homeOf(target), String.join(" ", w));
        return !ACCESS.contains(label);
    }

    /** Send a command to another home to run. */
    void send(CommandSender sender, String home, String cmd) {
        String self = plugin.hlc().homeId();
        if (home == null || home.isEmpty() || home.equals(self)) {
            Bukkit.dispatchCommand(sender, cmd);
            return;
        }
        if (!plugin.link().connected()) {
            sender.sendMessage(Component.text("Not linked to the sync service: cannot reach " + home + ".", NamedTextColor.RED));
            return;
        }
        RemoteCommand.Builder c = RemoteCommand.newBuilder().setCommandId(Ids.bytes(UUID.randomUUID()))
                .setTargetHome(home).setFromHome(self).setSenderName(sender.getName()).setCommand(cmd);
        if (sender instanceof Player p) c.setSenderId(Ids.bytes(p.getUniqueId()));
        plugin.link().send(Envelope.newBuilder().setCommand(c).build(), true);
        sender.sendMessage(Component.text("Sent to " + home + ": /" + cmd, NamedTextColor.GRAY));
        plugin.getLogger().info(sender.getName() + " sent /" + cmd + " to " + home);
    }

    /** A command from another home: run it if it is for us and the sender is an op here too. */
    void receive(RemoteCommand c) {
        if (!c.getTargetHome().equals(plugin.hlc().homeId())) return;
        String who = c.getSenderName() + "@" + c.getFromHome();
        UUID id = Ids.uuid(c.getSenderId());
        OfflinePlayer op = id == null ? null : Bukkit.getOfflinePlayer(id);
        if (op == null || !op.isOp()) {
            plugin.getLogger().warning(who + " tried /" + c.getCommand() + " here but is not an op here");
            reply(c, List.of("Not run: " + c.getSenderName() + " is not an op at " + c.getTargetHome()
                    + (id == null ? " (commands from a console are never run at another home)" : "") + "."), true);
            return;
        }
        String label = c.getCommand().trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
        if (label.contains(":")) label = label.substring(label.indexOf(':') + 1);
        if (plugin.votes().sharedOps() && (label.equals("op") || label.equals("deop"))) {
            reply(c, List.of("Not run: ops are shared between homes now; /" + label + " at your own home starts a vote."), true);
            return;
        }
        plugin.getLogger().info(who + " ran /" + c.getCommand());
        List<String> lines = new ArrayList<>();
        CommandSender as = Bukkit.createCommandSender(m -> lines.add(PlainTextComponentSerializer.plainText().serialize(m)));
        boolean known;
        try {
            known = Bukkit.dispatchCommand(as, c.getCommand());
        } catch (RuntimeException ex) {
            lines.add("Failed: " + ex.getMessage());
            known = true;
        }
        if (!known) lines.add("Unknown command at " + c.getTargetHome() + ".");
        // Some commands answer a tick later.
        Bukkit.getScheduler().runTaskLater(plugin, () -> reply(c, lines.isEmpty() ? List.of("Done.") : lines, false), 2);
    }

    private void reply(RemoteCommand c, List<String> lines, boolean refused) {
        plugin.link().send(Envelope.newBuilder().setReply(CommandReply.newBuilder().setCommandId(c.getCommandId())
                .setToHome(c.getFromHome()).setSenderId(c.getSenderId()).setFromHome(c.getTargetHome())
                .addAllLines(lines.size() > 20 ? lines.subList(0, 20) : lines).setRefused(refused)).build(), true);
    }

    /** What another home's command printed: show it to whoever sent it. */
    void receive(CommandReply r) {
        if (!r.getToHome().equals(plugin.hlc().homeId())) return;
        UUID id = Ids.uuid(r.getSenderId());
        CommandSender to = id == null ? null : Bukkit.getPlayer(id);
        if (to == null) to = Bukkit.getConsoleSender(); // They left: the log keeps it.
        NamedTextColor color = r.getRefused() ? NamedTextColor.RED : NamedTextColor.GRAY;
        for (String line : r.getLinesList()) to.sendMessage(Component.text("[" + r.getFromHome() + "] " + line, color));
    }
}
