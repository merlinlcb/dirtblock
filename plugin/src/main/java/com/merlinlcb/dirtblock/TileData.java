package com.merlinlcb.dirtblock;

import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.TileState;

import java.lang.reflect.Method;
import java.util.Set;

/**
 * A block's extra data (banner patterns, skull owner, spawner settings, beacon effects, jukebox
 * disc, lectern page, bees, a container's name and lock...), read and written as SNBT text.
 *
 * Paper's API has no call for this, so it goes through the server's own block entity state by
 * reflection (Paper runs with Mojang's names, which stay put within a game version). If the
 * server's classes change, both calls give up quietly and only the block itself is shared.
 *
 * Items in containers are not part of it: SharedContainers shares those, with their own stamps.
 * Items in blocks that are not containers (campfire food, the loot in suspicious sand) are.
 * Signs are not either: SharedSigns has them.
 */
final class TileData {
    /** Item lists of containers: kept as they are here when another home's data is written. */
    private static final Set<String> ITEMS = Set.of("Items", "item", "Book", "RecordItem");
    /** Count down or tick by themselves at every home: not a change worth sending. */
    private static final Set<String> TICKING = Set.of("Delay", "cooking_time_spent", "cooking_total_time",
            "lit_time_remaining", "lit_total_time", "BrewTime", "Fuel", "Levels", "OutputSignal", "CookingTimes",
            "CookingTotalTimes", "Age", "Target", "listener", "last_vibration_frequency", "ticks_since_song_started",
            "warning_level", "cooldown_ends_at", "server_data", "spawn_potentials_cooldown", "TransferCooldown");
    private static final Set<String> PLACE = Set.of("x", "y", "z", "id", "keepPacked");

    private static Method snapshot, load, parse, remove, get;
    private static boolean broken;

    private TileData() {}

    private static boolean init(Object state) {
        if (broken) return false;
        if (snapshot != null) return true;
        try {
            Class<?> c = state.getClass();
            while (c != null && !c.getSimpleName().equals("CraftBlockEntityState")) c = c.getSuperclass();
            if (c == null) return false;
            snapshot = c.getMethod("getSnapshotNBT");
            Class<?> tag = snapshot.getReturnType();
            load = c.getMethod("loadData", tag);
            parse = Class.forName("net.minecraft.nbt.TagParser", true, tag.getClassLoader()).getMethod("parseCompoundFully", String.class);
            remove = tag.getMethod("remove", String.class);
            get = tag.getMethod("get", String.class);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            broken = true;
            return false;
        }
    }

    /** True for blocks whose data this class shares. */
    static boolean shares(BlockState st) {
        return st instanceof TileState && !(st instanceof Sign);
    }

    /** The block's data as SNBT, without its place and without items; null if it has none. */
    static String read(Block b) {
        BlockState st = b.getState();
        if (!shares(st) || !init(st)) return null;
        try {
            Object tag = snapshot.invoke(st);
            for (String k : PLACE) remove.invoke(tag, k);
            if (SharedContainers.inventory(b) != null) for (String k : ITEMS) remove.invoke(tag, k);
            return tag.toString();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** As read, also without the parts that tick by themselves: for telling whether a player changed it. */
    static String steady(Block b) {
        String s = read(b);
        if (s == null) return null;
        try {
            Object tag = parse.invoke(null, s);
            for (String k : TICKING) remove.invoke(tag, k);
            return tag.toString();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return s;
        }
    }

    /** Write another home's data here. Items held here stay. False if it could not be written. */
    static boolean write(Block b, String snbt) {
        if (snbt == null || snbt.isEmpty()) return false;
        BlockState st = b.getState();
        if (!shares(st) || !init(st)) return false;
        try {
            Object incoming = parse.invoke(null, snbt);
            Object here = snapshot.invoke(st);
            Method put = here.getClass().getMethod("put", String.class, get.getReturnType());
            if (SharedContainers.inventory(b) != null) for (String k : ITEMS) {
                Object v = get.invoke(here, k);
                if (v != null) put.invoke(incoming, k, v);
                else remove.invoke(incoming, k);
            }
            for (String k : PLACE) {
                Object v = get.invoke(here, k);
                if (v != null) put.invoke(incoming, k, v);
            }
            load.invoke(st, incoming);
            st.update(true, false);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }
}
