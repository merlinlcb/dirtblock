package com.merlinlcb.dirtblock;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.merlinlcb.dirtblock.proto.PluginRequest;
import com.merlinlcb.dirtblock.proto.Setting;
import io.papermc.paper.ban.BanListType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.BanEntry;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Settings every home shares: bans (players and addresses), game rules, difficulty, the world
 * border and the world spawn. The sync service keeps them (see ops.rs): each home's first
 * settings start them, the first home's winning where they differ, and after that the latest
 * change by an op or a console. Here the game's own commands run as usual; afterwards what they
 * changed goes to every home. Main thread throughout.
 */
final class SharedSettings {
    private final DirtblockPlugin plugin;
    /** The shared settings as last sent; null until the sync service has sent them. */
    private volatile Map<String, String> shared;

    SharedSettings(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    /** Which settings a command can change: the key prefix, or null if none. */
    private static String prefixOf(String label) {
        return switch (label) {
            case "ban", "pardon", "unban", "tempban" -> "ban:"; // unban, tempban: plugins such as Merlin
            case "ban-ip", "pardon-ip", "unban-ip", "unbanip" -> "banip:";
            case "gamerule" -> "gamerule:";
            case "difficulty" -> "difficulty";
            case "worldborder" -> "border:";
            case "setworldspawn" -> "spawn:";
            default -> null;
        };
    }

    /** This server's settings now. The spawn is left out of a seed: a home's spawn only fits its own terrain. */
    static Map<String, String> read(boolean withSpawn) {
        Map<String, String> m = new TreeMap<>();
        for (BanEntry<PlayerProfile> e : Bukkit.getBanList(BanListType.PROFILE).<BanEntry<PlayerProfile>>getEntries()) {
            PlayerProfile p = e.getBanTarget();
            if (p == null || p.getId() == null || (e.getExpiration() != null)) continue; // a timed ban stays where it was made
            m.put("ban:" + p.getId(), (p.getName() == null ? "" : p.getName()) + "\t" + nn(e.getReason()));
        }
        for (BanEntry<InetAddress> e : Bukkit.getBanList(BanListType.IP).<BanEntry<InetAddress>>getEntries()) {
            if (e.getBanTarget() == null || e.getExpiration() != null) continue;
            m.put("banip:" + e.getBanTarget().getHostAddress(), "\t" + nn(e.getReason()));
        }
        World main = Bukkit.getWorlds().getFirst();
        m.put("difficulty", main.getDifficulty().name().toLowerCase(Locale.ROOT));
        for (World w : Bukkit.getWorlds()) {
            String dim = Ids.dimension(w);
            for (GameRule<?> r : Registry.GAME_RULE) {
                Object v;
                try {
                    v = w.getGameRuleValue(r);
                } catch (IllegalArgumentException e) {
                    continue; // behind a feature flag this world does not have
                }
                if (v != null) m.put("gamerule:" + dim + ":" + r.getKey().asString(), String.valueOf(v));
            }
            WorldBorder b = w.getWorldBorder();
            m.put("border:" + dim, String.format(Locale.ROOT, "%.1f %.1f %.1f", b.getCenter().getX(), b.getCenter().getZ(), b.getSize()));
        }
        if (withSpawn) {
            Location s = main.getSpawnLocation();
            m.put("spawn:" + Ids.dimension(main), String.format(Locale.ROOT, "%d %d %d %.1f", s.getBlockX(), s.getBlockY(), s.getBlockZ(), s.getYaw()));
        }
        return m;
    }

    private static String nn(String s) {
        return s == null ? "" : s.replace('\t', ' ');
    }

    /** At start: this server's settings, which count only the first time this home shares them. */
    PluginRequest.Builder seed() {
        PluginRequest.Builder r = PluginRequest.newBuilder().setKind("setseed");
        read(false).forEach((k, v) -> r.addSettings(Setting.newBuilder().setKey(k).setValue(v)));
        return r;
    }

    /** Make this server's settings match the shared ones. */
    void apply(List<Setting> list) {
        Map<String, String> want = new HashMap<>();
        for (Setting s : list) want.put(s.getKey(), s.getValue());
        shared = want;
        Map<String, String> have = read(true);
        // Bans that are not shared are pardoned (as the whitelist does); other settings without a
        // shared value are left as they are.
        for (String k : have.keySet()) {
            if ((k.startsWith("ban:") || k.startsWith("banip:")) && !want.containsKey(k)) set(k, "");
        }
        for (var e : want.entrySet()) {
            if (!e.getValue().equals(have.get(e.getKey()))) set(e.getKey(), e.getValue());
        }
    }

    /** Put one shared setting in place here. An empty value unsets it. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void set(String key, String value) {
        try {
            int c = key.indexOf(':');
            String kind = c < 0 ? key : key.substring(0, c), rest = c < 0 ? "" : key.substring(c + 1);
            String[] v = value.split("\t", -1);
            switch (kind) {
                case "ban" -> {
                    UUID id = UUID.fromString(rest);
                    var bans = Bukkit.getBanList(BanListType.PROFILE);
                    PlayerProfile p = Bukkit.createProfile(id, v[0].isEmpty() ? null : v[0]);
                    if (value.isEmpty()) {
                        bans.pardon(p);
                        log("pardoned " + id);
                    } else {
                        bans.addBan(p, v.length > 1 ? v[1] : "", (java.util.Date) null, "Dirtblock");
                        Player on = Bukkit.getPlayer(id);
                        if (on != null) on.kick(Component.text("You are banned from this server."));
                        log("banned " + v[0]);
                    }
                }
                case "banip" -> {
                    InetAddress a = InetAddress.ofLiteral(rest);
                    var bans = Bukkit.getBanList(BanListType.IP);
                    if (value.isEmpty()) {
                        bans.pardon(a);
                        log("pardoned " + rest);
                    } else {
                        bans.addBan(a, v.length > 1 ? v[1] : "", (java.util.Date) null, "Dirtblock");
                        for (Player p : Bukkit.getOnlinePlayers()) {
                            if (p.getAddress() != null && a.equals(p.getAddress().getAddress())) p.kick(Component.text("You are banned from this server."));
                        }
                        log("banned " + rest);
                    }
                }
                case "difficulty" -> {
                    Difficulty d = Difficulty.valueOf(value.toUpperCase(Locale.ROOT));
                    for (World w : Bukkit.getWorlds()) w.setDifficulty(d);
                    log("difficulty " + value);
                }
                case "gamerule" -> {
                    int d = rest.lastIndexOf(':', rest.lastIndexOf(':') - 1);
                    World w = Ids.world(rest.substring(0, d));
                    GameRule r = Registry.GAME_RULE.get(org.bukkit.NamespacedKey.fromString(rest.substring(d + 1)));
                    if (w == null || r == null || value.isEmpty()) return;
                    Object val = r.getType() == Boolean.class ? (Object) Boolean.parseBoolean(value) : (Object) Integer.parseInt(value);
                    w.setGameRule(r, val);
                    log(r.getKey().asString() + " = " + value + " in " + rest.substring(0, d));
                }
                case "border" -> {
                    World w = Ids.world(rest);
                    String[] n = value.split(" ");
                    if (w == null || n.length < 3) return;
                    WorldBorder b = w.getWorldBorder();
                    b.setCenter(Double.parseDouble(n[0]), Double.parseDouble(n[1]));
                    b.setSize(Double.parseDouble(n[2]));
                    log("world border of " + rest + ": " + value);
                }
                case "spawn" -> {
                    World w = Ids.world(rest);
                    String[] n = value.split(" ");
                    if (w == null || n.length < 4) return;
                    w.setSpawnLocation(Integer.parseInt(n[0]), Integer.parseInt(n[1]), Integer.parseInt(n[2]), Float.parseFloat(n[3]));
                    log("world spawn: " + value);
                }
                default -> {}
            }
        } catch (RuntimeException e) {
            plugin.getLogger().warning("Shared setting " + key + " = " + value + " could not be put in place: " + e);
        }
    }

    private void log(String what) {
        plugin.getLogger().info("Shared settings: " + what);
    }

    /**
     * A command that may change shared settings: the game runs it here as usual, then what it
     * changed goes to every home. True if it is one (it still runs here).
     */
    boolean command(CommandSender sender, String label) {
        String prefix = prefixOf(label);
        if (prefix == null || shared == null) return false;
        // After the game has run it; a ban looks the player up, which can take a moment.
        for (long t : new long[] {1, 40}) Bukkit.getScheduler().runTaskLater(plugin, () -> share(sender, prefix), t);
        return true;
    }

    /** Send how this server's settings under {@code prefix} differ from the shared ones. */
    private void share(CommandSender sender, String prefix) {
        Map<String, String> was = shared;
        if (was == null) return;
        Map<String, String> have = read(true);
        PluginRequest.Builder r = PluginRequest.newBuilder().setKind("set");
        Map<String, String> next = new HashMap<>(was);
        java.util.Set<String> keys = new java.util.TreeSet<>(have.keySet());
        keys.addAll(was.keySet());
        for (String k : keys) {
            if (!k.startsWith(prefix)) continue;
            String now = have.getOrDefault(k, "");
            if (now.equals(was.getOrDefault(k, ""))) continue;
            r.addSettings(Setting.newBuilder().setKey(k).setValue(now));
            if (now.isEmpty()) next.remove(k); else next.put(k, now);
        }
        if (r.getSettingsCount() == 0) return;
        if (!plugin.link().connected()) {
            sender.sendMessage(Component.text("The sync service is not connected: this changed it here only, and the shared settings put it back.", NamedTextColor.RED));
            return;
        }
        shared = next; // counted as sent: the second check must not send it again
        plugin.votes().ask(sender, r);
    }
}
