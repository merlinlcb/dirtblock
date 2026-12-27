package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.SignText;
import com.merlinlcb.dirtblock.proto.Stamp;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.DyeColor;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.persistence.PersistentDataType;

import java.util.List;
import java.util.UUID;

/**
 * Sign text. Block changes carry only the block state, so a sign's words, colour, glow and wax
 * travel as their own change: the whole sign, sent the tick after a player writes on it or uses
 * dye, glow ink, an ink sac or honeycomb on it. Each sign keeps the stamp of its text in its own
 * data, so a late, older text never replaces a newer one, even after a restart.
 */
final class SharedSigns implements Listener {
    private static final GsonComponentSerializer GSON = GsonComponentSerializer.gson();
    private final DirtblockPlugin plugin;
    private final NamespacedKey stampKey;
    private int sent, applied, stale;

    SharedSigns(DirtblockPlugin plugin) {
        this.plugin = plugin;
        this.stampKey = new NamespacedKey(plugin, "sign_stamp");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent e) {
        UUID who = e.getPlayer().getUniqueId();
        Block b = e.getBlock();
        Bukkit.getScheduler().runTask(plugin, () -> send(b, who));
    }

    /** Dye, glow ink, ink sacs and honeycomb change a sign without a SignChangeEvent. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getClickedBlock() == null || e.getItem() == null) return;
        Block b = e.getClickedBlock();
        if (!(b.getState(false) instanceof Sign before)) return;
        String was = snapshot(before);
        UUID who = e.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (b.getState(false) instanceof Sign after && !snapshot(after).equals(was)) send(b, who);
        });
    }

    private static String snapshot(Sign s) {
        return text(s).toString();
    }

    private static SignText.Builder text(Sign s) {
        SignText.Builder t = SignText.newBuilder();
        SignSide f = s.getSide(Side.FRONT), k = s.getSide(Side.BACK);
        for (Component c : f.lines()) t.addFront(GSON.serialize(c));
        for (Component c : k.lines()) t.addBack(GSON.serialize(c));
        if (f.getColor() != null) t.setFrontColor(f.getColor().name());
        if (k.getColor() != null) t.setBackColor(k.getColor().name());
        return t.setFrontGlow(f.isGlowingText()).setBackGlow(k.isGlowingText()).setWaxed(s.isWaxed());
    }

    void send(Block b, UUID who) {
        if (!(b.getState() instanceof Sign s)) return;
        SignText.Builder t = text(s).setDimension(Ids.dimension(b.getWorld())).setX(b.getX()).setY(b.getY()).setZ(b.getZ());
        Stamp stamp = plugin.hlc().now();
        s.getPersistentDataContainer().set(stampKey, PersistentDataType.STRING, fmt(stamp));
        s.update(true, false);
        Change.Builder c = Change.newBuilder().setStamp(stamp).setSign(t);
        if (who != null) c.setPlayerId(Ids.bytes(who));
        plugin.link().send(Envelope.newBuilder().setChange(c).build(), false);
        sent++;
        if (plugin.debug) plugin.getLogger().info("sending sign " + b.getX() + " " + b.getY() + " " + b.getZ());
    }

    /** A sign change from another home, or one of ours made again after a crash. */
    void apply(Change c) {
        SignText t = c.getSign();
        World w = Ids.world(t.getDimension());
        if (w == null) return;
        Block b = w.getBlockAt(t.getX(), t.getY(), t.getZ());
        if (!(b.getState() instanceof Sign s)) return; // broken (or not placed yet): nothing to write on
        Stamp have = parse(s.getPersistentDataContainer().get(stampKey, PersistentDataType.STRING));
        if (have != null && Hlc.ORDER.compare(have, c.getStamp()) >= 0) {
            stale++;
            return;
        }
        write(s.getSide(Side.FRONT), t.getFrontList(), t.getFrontColor(), t.getFrontGlow());
        write(s.getSide(Side.BACK), t.getBackList(), t.getBackColor(), t.getBackGlow());
        s.setWaxed(t.getWaxed());
        s.getPersistentDataContainer().set(stampKey, PersistentDataType.STRING, fmt(c.getStamp()));
        s.update(true, false);
        applied++;
    }

    private static void write(SignSide side, List<String> lines, String color, boolean glow) {
        for (int i = 0; i < 4; i++) {
            Component line = Component.empty();
            if (i < lines.size()) {
                try {
                    line = GSON.deserialize(lines.get(i));
                } catch (RuntimeException ignored) {
                    // a line we can't read stays blank
                }
            }
            side.line(i, line);
        }
        if (!color.isEmpty()) {
            try {
                side.setColor(DyeColor.valueOf(color));
            } catch (IllegalArgumentException ignored) {
                // unknown colour: keep this one
            }
        }
        side.setGlowingText(glow);
    }

    private static String fmt(Stamp s) {
        return s.getTimeMs() + "." + s.getCounter() + "@" + s.getHomeId();
    }

    private static Stamp parse(String v) {
        if (v == null) return null;
        try {
            int dot = v.indexOf('.'), at = v.indexOf('@');
            return Stamp.newBuilder().setTimeMs(Long.parseLong(v.substring(0, dot)))
                    .setCounter(Integer.parseInt(v.substring(dot + 1, at))).setHomeId(v.substring(at + 1)).build();
        } catch (RuntimeException e) {
            return null;
        }
    }

    String status() {
        return "Signs: " + sent + " sent, " + applied + " written from other homes, " + stale + " older texts ignored";
    }
}
