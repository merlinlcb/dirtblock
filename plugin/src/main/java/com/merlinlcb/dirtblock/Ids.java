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
}
