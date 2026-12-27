package com.merlinlcb.dirtblock;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Players at other homes as entries in the tab list. Paper has no API for entries without a
 * player, so this builds the game's own player-info packets by reflection. If the game's classes
 * change, it says so once and turns itself off (the footer still names everyone).
 *
 * Each entry has its own id, made from the player's, so the entry can never be mixed up with the
 * player's real one when they come to play at this home.
 */
final class TabList {
    record Entry(UUID player, String name, Component display, String skinValue, String skinSignature) {}

    private final Logger log;
    private boolean ok;
    private Constructor<?> entryNew, updateNew, removeNew;
    private Object survival;
    private EnumSet<?> actions;
    private Method asVanilla;

    @SuppressWarnings({"rawtypes", "unchecked"})
    TabList(Logger log) {
        this.log = log;
        try {
            String g = "net.minecraft.network.protocol.game.";
            Class<?> update = Class.forName(g + "ClientboundPlayerInfoUpdatePacket");
            Class<?> entry = Class.forName(g + "ClientboundPlayerInfoUpdatePacket$Entry");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Class<Enum> action = (Class<Enum>) Class.forName(g + "ClientboundPlayerInfoUpdatePacket$Action");
            Class<?> gameType = Class.forName("net.minecraft.world.level.GameType");
            Class<?> profile = Class.forName("com.mojang.authlib.GameProfile");
            Class<?> component = Class.forName("net.minecraft.network.chat.Component");
            Class<?> chat = Class.forName("net.minecraft.network.chat.RemoteChatSession$Data");
            entryNew = entry.getConstructor(UUID.class, profile, boolean.class, int.class, gameType, component,
                    boolean.class, int.class, chat);
            updateNew = update.getConstructor(EnumSet.class, List.class);
            removeNew = Class.forName(g + "ClientboundPlayerInfoRemovePacket").getConstructor(List.class);
            survival = gameType.getField("SURVIVAL").get(null);
            @SuppressWarnings({"rawtypes", "unchecked"})
            EnumSet a = EnumSet.noneOf(action);
            for (String n : List.of("ADD_PLAYER", "UPDATE_GAME_MODE", "UPDATE_LISTED", "UPDATE_LATENCY",
                    "UPDATE_DISPLAY_NAME", "UPDATE_HAT")) {
                a.add(Enum.valueOf(action, n));
            }
            actions = a;
            asVanilla = Class.forName("io.papermc.paper.adventure.PaperAdventure").getMethod("asVanilla", Component.class);
            ok = true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            log.warning("Tab list: this Paper's player-info packets are not as expected (" + e
                    + "); players at other homes are named in the tab list's footer only.");
        }
    }

    boolean works() { return ok; }

    static UUID entryId(UUID player) {
        return UUID.nameUUIDFromBytes(("dirtblock-tab:" + player).getBytes(StandardCharsets.UTF_8));
    }

    /** The packet that adds (or updates) these entries. */
    Object addPacket(Collection<Entry> entries) throws ReflectiveOperationException {
        List<Object> list = new ArrayList<>();
        for (Entry e : entries) {
            UUID id = entryId(e.player());
            PlayerProfile p = Bukkit.createProfile(id, e.name().length() > 16 ? e.name().substring(0, 16) : e.name());
            if (!e.skinValue().isEmpty()) {
                p.setProperty(new ProfileProperty("textures", e.skinValue(), e.skinSignature().isEmpty() ? null : e.skinSignature()));
            }
            Object gp = p.getClass().getMethod("buildGameProfile").invoke(p);
            list.add(entryNew.newInstance(id, gp, true, 0, survival, asVanilla.invoke(null, e.display()), true, 0, null));
        }
        return updateNew.newInstance(actions, list);
    }

    Object removePacket(Collection<UUID> players) throws ReflectiveOperationException {
        List<UUID> ids = new ArrayList<>();
        for (UUID u : players) ids.add(entryId(u));
        return removeNew.newInstance(ids);
    }

    void add(Collection<Player> to, Collection<Entry> entries) {
        if (!ok || entries.isEmpty() || to.isEmpty()) return;
        try {
            Object packet = addPacket(entries);
            for (Player p : to) send(p, packet);
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    void remove(Collection<Player> to, Collection<UUID> players) {
        if (!ok || players.isEmpty() || to.isEmpty()) return;
        try {
            Object packet = removePacket(players);
            for (Player p : to) send(p, packet);
        } catch (ReflectiveOperationException | RuntimeException e) {
            fail(e);
        }
    }

    private static void send(Player p, Object packet) throws ReflectiveOperationException {
        Object handle = p.getClass().getMethod("getHandle").invoke(p);
        Object conn = handle.getClass().getField("connection").get(handle);
        Class<?> packetType = Class.forName("net.minecraft.network.protocol.Packet");
        conn.getClass().getMethod("send", packetType).invoke(conn, packet);
    }

    private void fail(Exception e) {
        ok = false;
        log.warning("Tab list entries turned off: " + e);
    }

    /**
     * Test helper: build and encode the add and remove packets the way the game would send them,
     * and say how many bytes each took. Proves the reflection fits this Paper without a client.
     */
    String selfTest(Collection<Entry> entries) {
        if (!ok) return "TAB off";
        try {
            Object add = addPacket(entries);
            Object rem = removePacket(entries.stream().map(Entry::player).toList());
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            Object access = server.getClass().getMethod("registryAccess").invoke(server);
            Class<?> regAccess = Class.forName("net.minecraft.core.RegistryAccess");
            Class<?> rfbb = Class.forName("net.minecraft.network.RegistryFriendlyByteBuf");
            Class<?> byteBuf = Class.forName("io.netty.buffer.ByteBuf");
            Object buf = Class.forName("io.netty.buffer.Unpooled").getMethod("buffer").invoke(null);
            Object rbuf = rfbb.getConstructor(byteBuf, regAccess).newInstance(buf, access);
            int a = encode(add, rbuf), r = encode(rem, rbuf);
            List<?> listed = (List<?>) add.getClass().getMethod("entries").invoke(add);
            StringBuilder names = new StringBuilder();
            for (Object en : listed) {
                Object gp = en.getClass().getMethod("profile").invoke(en);
                names.append(' ').append(gp.getClass().getMethod("name").invoke(gp));
            }
            return "TAB ok entries=" + listed.size() + " add=" + a + "B remove=" + r + "B" + names;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "TAB failed " + e;
        }
    }

    private static int encode(Object packet, Object buf) throws ReflectiveOperationException {
        Object codec = packet.getClass().getField("STREAM_CODEC").get(null);
        int before = (int) buf.getClass().getMethod("writerIndex").invoke(buf);
        for (Method m : codec.getClass().getMethods()) {
            if (m.getName().equals("encode") && m.getParameterCount() == 2) {
                m.setAccessible(true);
                m.invoke(codec, buf, packet);
                return (int) buf.getClass().getMethod("writerIndex").invoke(buf) - before;
            }
        }
        throw new NoSuchMethodException("encode");
    }
}
