package com.merlinlcb.dirtblock;

import com.merlinlcb.dirtblock.proto.Change;
import com.merlinlcb.dirtblock.proto.Envelope;
import com.merlinlcb.dirtblock.proto.Weather;
import com.merlinlcb.dirtblock.proto.WorldClock;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.weather.ThunderChangeEvent;
import org.bukkit.event.weather.WeatherChangeEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/**
 * Day clock and weather, the same at every home.
 *
 * <p>The clock is a base: from {@code set_at_ms} on, the time is {@code full_time} plus one tick per
 * 50 ms of wall time. Every home steers its own clock to that every second, so a lagging server
 * catches up instead of drifting. When the time jumps here (players sleep, {@code /time}), this
 * home sends a new base; the newest base wins everywhere. Weather works the same way: a change
 * here is sent with its durations, and the newest one wins.
 *
 * <p>Only the main world is shared: the other dimensions follow its clock.
 */
final class SharedWorld implements Listener {
    /** How far a clock may wander before it is corrected, in ticks (2 seconds). */
    private static final long CLOCK_SLACK = 40;
    /** After linking, how long to wait for catch-up before claiming the clock ourselves. */
    private static final long CLAIM_WAIT_MS = 10_000;

    private final DirtblockPlugin plugin;
    private final Path file;
    private long baseTime = -1;
    private long baseAt;
    private long weatherAt;
    private long linkedAt = -1;
    private boolean applying;
    private boolean clockPending;
    private boolean weatherPending;
    /** The weather all homes last agreed on (rain, thunder while raining); null until known. */
    private Boolean sharedStorm, sharedThunder;
    /** Shortest duration applied from another home: anything shorter flips the weather straight back. */
    private static final int MIN_WEATHER_TICKS = 600;

    SharedWorld(DirtblockPlugin plugin, Path file) {
        this.plugin = plugin;
        this.file = file;
        load();
    }

    private static World main() {
        return Bukkit.getWorlds().getFirst();
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    void linkUp() {
        linkedAt = now();
    }

    void linkDown() {
        linkedAt = -1;
    }

    /** Called once a second from the plugin's tick. */
    void tick() {
        World w = main();
        if (baseTime < 0) {
            // Nobody has set the clock yet, even after catch-up: this home's time becomes the base.
            if (linkedAt > 0 && now() - linkedAt > CLAIM_WAIT_MS) claimClock();
            return;
        }
        steer(w);
    }

    private void steer(World w) {
        if (!Boolean.TRUE.equals(w.getGameRuleValue(GameRules.ADVANCE_TIME))) return;
        long expected = baseTime + (now() - baseAt) / 50;
        long actual = w.getFullTime();
        if (Math.abs(actual - expected) <= CLOCK_SLACK) return;
        if (plugin.debug) plugin.getLogger().info("clock " + actual + " -> " + expected);
        applying = true;
        try {
            w.setFullTime(expected);
        } finally {
            applying = false;
        }
    }

    private void claimClock() {
        World w = main();
        baseTime = w.getFullTime();
        baseAt = now();
        WorldClock c = WorldClock.newBuilder().setDimension(Ids.dimension(w))
                .setFullTime(baseTime).setSetAtMs(baseAt).build();
        plugin.link().send(Envelope.newBuilder().setChange(Change.newBuilder().setClock(c)).build(), false);
        if (plugin.debug) plugin.getLogger().info("sending clock " + baseTime);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTimeSkip(ClockTimeSkipEvent e) {
        if (applying || clockPending) return;
        // The jump happens after the event: read the new time next tick.
        clockPending = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            clockPending = false;
            claimClock();
        });
    }

    void receive(WorldClock c) {
        if (!c.getDimension().equals(Ids.dimension(main()))) return;
        if (c.getSetAtMs() <= baseAt && baseTime >= 0) return; // older than what we follow
        baseTime = c.getFullTime();
        baseAt = c.getSetAtMs();
        steer(main());
    }

    // ---- weather --------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWeather(WeatherChangeEvent e) {
        if (e.getWorld().equals(main())) weatherChanged();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onThunder(ThunderChangeEvent e) {
        if (e.getWorld().equals(main())) weatherChanged();
    }

    private void weatherChanged() {
        if (applying || weatherPending) return;
        weatherPending = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            weatherPending = false;
            World w = main();
            boolean storm = w.hasStorm(), thunder = storm && w.isThundering();
            // Only a change players can see is shared. The thunder flag flips by itself in clear
            // weather, and an applied change can fire events of its own; neither goes back out.
            if (Boolean.valueOf(storm).equals(sharedStorm) && Boolean.valueOf(thunder).equals(sharedThunder)) return;
            sharedStorm = storm;
            sharedThunder = thunder;
            weatherAt = now();
            Weather m = Weather.newBuilder().setDimension(Ids.dimension(w))
                    .setStorm(storm).setThunder(thunder)
                    .setWeatherTicks(w.getWeatherDuration()).setThunderTicks(w.getThunderDuration())
                    .setClearTicks(w.getClearWeatherDuration()).setSetAtMs(weatherAt).build();
            plugin.link().send(Envelope.newBuilder().setChange(Change.newBuilder().setWeather(m)).build(), false);
            if (plugin.debug) plugin.getLogger().info("sending weather storm=" + m.getStorm() + " thunder=" + m.getThunder());
        });
    }

    void receive(Weather m) {
        World w = main();
        if (!m.getDimension().equals(Ids.dimension(w)) || m.getSetAtMs() <= weatherAt) return;
        weatherAt = m.getSetAtMs();
        boolean storm = m.getStorm(), thunder = storm && m.getThunder();
        sharedStorm = storm;
        sharedThunder = thunder;
        applying = true;
        try {
            w.setStorm(storm);
            if (storm) w.setWeatherDuration(Math.max(MIN_WEATHER_TICKS, m.getWeatherTicks()));
            else w.setClearWeatherDuration(Math.max(MIN_WEATHER_TICKS, m.getClearTicks() > 0 ? m.getClearTicks() : m.getWeatherTicks()));
            w.setThundering(thunder);
            if (storm) w.setThunderDuration(Math.max(MIN_WEATHER_TICKS, m.getThunderTicks()));
        } finally {
            applying = false;
        }
    }

    // ---- saved state ------------------------------------------------------------------------

    private void load() {
        if (!Files.exists(file)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(file)) {
            p.load(r);
            baseTime = Long.parseLong(p.getProperty("clock.time", "-1"));
            baseAt = Long.parseLong(p.getProperty("clock.set-at", "0"));
            weatherAt = Long.parseLong(p.getProperty("weather.set-at", "0"));
        } catch (IOException | NumberFormatException e) {
            plugin.getLogger().warning("Could not read " + file + ": " + e);
        }
    }

    void save() {
        Properties p = new Properties();
        p.setProperty("clock.time", Long.toString(baseTime));
        p.setProperty("clock.set-at", Long.toString(baseAt));
        p.setProperty("weather.set-at", Long.toString(weatherAt));
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp)) {
                p.store(w, "Dirtblock: the shared day clock and the newest weather this home follows");
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save " + file + ": " + e);
        }
    }
}
