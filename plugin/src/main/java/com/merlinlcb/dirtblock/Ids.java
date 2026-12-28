package com.merlinlcb.dirtblock;

import com.google.protobuf.ByteString;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.nio.ByteBuffer;
import java.util.UUID;

/** Small conversions shared by the senders and receivers. */
final class Ids {
    private Ids() {}

    static ByteString bytes(UUID id) {
        ByteBuffer b = ByteBuffer.allocate(16);
        b.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        return ByteString.copyFrom(b.array());
    }

    static UUID uuid(ByteString b) {
        if (b.size() != 16) return null;
        ByteBuffer buf = b.asReadOnlyByteBuffer();
        return new UUID(buf.getLong(), buf.getLong());
    }

    /** Worlds are named by their key (minecraft:overworld), which is the same at every home. */
    static String dimension(World w) {
        return w.getKey().toString();
    }

    static World world(String dimension) {
        NamespacedKey key = NamespacedKey.fromString(dimension);
        return key == null ? null : Bukkit.getWorld(key);
    }

    static UUID parse(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A block from "minecraft:overworld x y z". */
    static org.bukkit.block.Block block(String where) {
        String[] f = where.trim().split(" ");
        if (f.length != 4) return null;
        World w = world(f[0]);
        if (w == null) return null;
        try {
            return w.getBlockAt(Integer.parseInt(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A name as Adventure JSON (a nickname), or the plain name if there is none or it does not parse. */
    static net.kyori.adventure.text.Component component(String json, String name) {
        if (json == null || json.isEmpty()) return net.kyori.adventure.text.Component.text(name);
        try {
            return net.kyori.adventure.text.serializer.gson.GsonComponentSerializer.gson().deserialize(json);
        } catch (RuntimeException e) {
            return net.kyori.adventure.text.Component.text(name);
        }
    }

    /** A player's display name as Adventure JSON, or "" when it is just their name. */
    static String display(org.bukkit.entity.Player p) {
        net.kyori.adventure.text.Component d = p.displayName();
        if (d.equals(net.kyori.adventure.text.Component.text(p.getName()))) return "";
        return net.kyori.adventure.text.serializer.gson.GsonComponentSerializer.gson().serialize(d);
    }
}
