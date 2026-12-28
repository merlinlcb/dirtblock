package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.PluginData;
import com.google.protobuf.ByteString;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * What other plugins may use, so their own data and effects reach every home.
 *
 * <p>Get it with {@code Bukkit.getServicesManager().load(DirtblockApi.class)}, or without compiling
 * against Dirtblock: {@code plugin.getClass().getMethod("api").invoke(plugin)} on the "Dirtblock"
 * plugin. Every method takes and returns only JDK and Bukkit types, so calling it by reflection
 * works. Call it on the main thread.
 *
 * <p>Nicknames and vanish need no call: a player's display name (Player.displayName) is shown on
 * their mannequin, in the tab list and in chat at other homes, and a player with the "vanished"
 * metadata set true is not shown at other homes at all.
 */
public final class DirtblockApi {
    /** Data that came before anyone listened (during start-up, a catch-up often does), per channel. */
    private static final int WAITING_MAX = 50_000;

    private record Sub(Plugin owner, BiConsumer<String, byte[]> handler) {}

    private final DirtblockPlugin plugin;
    private final Map<String, List<Sub>> subs = new HashMap<>();
    private final Map<String, Deque<Object[]>> waiting = new HashMap<>();

    DirtblockApi(DirtblockPlugin plugin) {
        this.plugin = plugin;
    }

    /** This home's id. */
    public String homeId() {
        return plugin.hlc().homeId();
    }

    /** True while linked to the sync service (changes made meanwhile are kept and sent later). */
    public boolean linked() {
        return plugin.link().connected();
    }

    /** True if this player is playing at another home right now (shown here as a mannequin). */
    public boolean isRemote(UUID player) {
        return plugin.remote().homeOf(player) != null;
    }

    /** The home this player is playing at right now (this one included), or null if offline everywhere. */
    public String homeOf(UUID player) {
        if (Bukkit.getPlayer(player) != null) return homeId();
        return plugin.remote().homeOf(player);
    }

    /** Players at other homes right now: id to name. */
    public Map<UUID, String> remotePlayers() {
        Map<UUID, String> out = new HashMap<>();
        plugin.remote().list().keySet().forEach(id -> out.put(id, plugin.remote().nameOf(id)));
        return out;
    }

    /**
     * Send data to this channel at every other home. It is kept like any change: a home that is
     * away gets it when it comes back, in the order it was made. It is not handed back here.
     * Name channels after the plugin ("merlin:economy").
     */
    public void publish(String channel, byte[] payload) {
        Change c = Change.newBuilder()
                .setData(PluginData.newBuilder().setChannel(channel).setPayload(ByteString.copyFrom(payload)))
                .build();
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
    }

    /**
     * Hear this channel: the handler gets the home it came from and the data, on the main thread.
     * Data that arrived before anyone listened is handed over now.
     */
    public void subscribe(Plugin owner, String channel, BiConsumer<String, byte[]> handler) {
        subs.computeIfAbsent(channel, k -> new ArrayList<>()).add(new Sub(owner, handler));
        Deque<Object[]> held = waiting.remove(channel);
        if (held == null) return;
        for (Object[] d : held) call(owner, handler, (String) d[0], (byte[]) d[1], channel);
    }

    /** Stop every handler this plugin added (Dirtblock also does this when that plugin stops). */
    public void unsubscribe(Plugin owner) {
        subs.values().forEach(l -> l.removeIf(s -> s.owner == owner));
        subs.values().removeIf(List::isEmpty);
    }

    /** Hide a player here from other homes (no mannequin, tab entry or count), or show them again. */
    public void setHidden(Player player, boolean hidden) {
        plugin.watcher().setHidden(player, hidden);
    }

    /** A plugin changed this block directly (setType, setBlockData): send it to every home. */
    public void changed(Block block) {
        plugin.watcher().touch(block, null);
    }

    void deliver(String home, PluginData d) {
        String channel = d.getChannel();
        byte[] data = d.getPayload().toByteArray();
        List<Sub> list = subs.get(channel);
        if (list == null || list.isEmpty()) {
            Deque<Object[]> q = waiting.computeIfAbsent(channel, k -> new ArrayDeque<>());
            if (q.size() >= WAITING_MAX) q.removeFirst();
            q.addLast(new Object[]{home, data});
            return;
        }
        for (Sub s : List.copyOf(list)) call(s.owner, s.handler, home, data, channel);
    }

    private void call(Plugin owner, BiConsumer<String, byte[]> h, String home, byte[] data, String channel) {
        if (!owner.isEnabled()) return;
        try {
            h.accept(home, data);
        } catch (RuntimeException e) {
            plugin.getLogger().warning(owner.getName() + " failed on shared data (" + channel + "): " + e);
        }
    }

    /** A plugin stopped: drop its handlers. */
    void pluginDisabled(Plugin p) {
        unsubscribe(p);
    }
}
