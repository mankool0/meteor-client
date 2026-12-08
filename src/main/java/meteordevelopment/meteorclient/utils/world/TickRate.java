/*
 * This file is part of the Meteor Client distribution (https://github.com/MeteorDevelopment/meteor-client).
 * Copyright (c) Meteor Development.
 */

package meteordevelopment.meteorclient.utils.world;

import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.utils.PreInit;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;
import net.minecraft.util.Mth;

import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Copied from <a href="https://github.com/S-B99/kamiblue/blob/feature/master/src/main/java/me/zeroeightsix/kami/util/LagCompensator.java">KAMI Blue</a>
 */
public class TickRate {
    public static TickRate INSTANCE = new TickRate();

    private final float[] tickRates = new float[20];
    private int nextIndex = 0;
    private long timeLastTimeUpdate = -1;
    private long timeGameJoined;

    // Server clock, from the server ticks between the last few time updates and when they arrived. Servers send one
    // every 20 ticks. Folia sends one every 20 ticks of the player's region, with the game time of the world, which
    // keeps going at 20 a second while the region lags. A time command sends one in between.
    private static final int TIME_UPDATES = 4;
    private static final int TICKS_PER_UPDATE = 20;
    private static final int MAX_GAME_TIME_GAP = 1200;
    // How far past the next time update's tick the clock may run: the tick it moved when the last update arrived, and a
    // tick for an update that arrives late
    private static final int LATE_UPDATE_TICKS = 2;
    private final Queue<long[]> receivedTimeUpdates = new ConcurrentLinkedQueue<>();
    private final long[] updateTicks = new long[TIME_UPDATES];
    private final long[] arrivals = new long[TIME_UPDATES];
    private int timeUpdates;
    private long lastGameTime;
    private double serverTick, serverTickOffset, serverTickRate = 20;

    private TickRate() {
    }

    // Subscribe before the first join, a late subscriber misses it and its first sample reads as 0 TPS
    @PreInit
    public static void init() {
        MeteorClient.EVENT_BUS.subscribe(INSTANCE);
    }

    @EventHandler
    private void onReceivePacket(PacketEvent.Receive event) {
        if (event.packet instanceof ClientboundSetTimePacket packet) {
            long now = System.currentTimeMillis();
            float timeElapsed = (now - timeLastTimeUpdate) / 1000.0F;
            tickRates[nextIndex] = Mth.clamp(20.0f / timeElapsed, 0.0f, 20.0f);
            nextIndex = (nextIndex + 1) % tickRates.length;
            timeLastTimeUpdate = now;

            // Received on the network thread, the clock is updated on the client thread
            receivedTimeUpdates.add(new long[]{packet.gameTime(), System.nanoTime()});
        }
    }

    @EventHandler
    private void onGameJoined(GameJoinedEvent event) {
        Arrays.fill(tickRates, 0);
        nextIndex = 0;
        timeGameJoined = timeLastTimeUpdate = System.currentTimeMillis();

        timeUpdates = 0;
        serverTickRate = 20;
    }

    @EventHandler(priority = EventPriority.HIGHEST + 100)
    private void onTick(TickEvent.Pre event) {
        for (long[] update; (update = receivedTimeUpdates.poll()) != null; ) onTimeUpdate(update[0], update[1]);
        if (timeUpdates == 0 || !Utils.canUpdate()) return;

        // Advance by the server ticks one client tick takes, but not past the next time update while it is late:
        // a stalled server doesn't tick, and the clock must not run ahead of it
        double next = serverTickOffset + updateTicks[timeUpdates - 1] + TICKS_PER_UPDATE + LATE_UPDATE_TICKS;
        serverTick = Math.min(serverTick + serverTickRate / 20, Math.max(serverTick, next));
    }

    private void onTimeUpdate(long gameTime, long arrival) {
        long ticks = 0;

        if (timeUpdates > 0) {
            long gameTicks = gameTime - lastGameTime;
            // Two updates in one tick (a time command), nothing to measure
            if (gameTicks == 0) return;

            // Another world or server: keep counting from where the clock is
            if (gameTicks < 0 || gameTicks > MAX_GAME_TIME_GAP) timeUpdates = 0;
            else ticks = updateTicks[timeUpdates - 1] + Math.min(gameTicks, TICKS_PER_UPDATE);
        }

        lastGameTime = gameTime;

        if (timeUpdates == TIME_UPDATES) {
            System.arraycopy(updateTicks, 1, updateTicks, 0, TIME_UPDATES - 1);
            System.arraycopy(arrivals, 1, arrivals, 0, TIME_UPDATES - 1);
            timeUpdates--;
        }

        updateTicks[timeUpdates] = ticks;
        arrivals[timeUpdates] = arrival;
        timeUpdates++;

        if (timeUpdates == 1) serverTickOffset = serverTick;
        else {
            serverTickRate = measureTickRate();
            // Catch up when the clock fell behind, the server ticked faster than measured
            serverTick = Math.max(serverTick, serverTickOffset + ticks);
        }
    }

    // Ticks per second over the last few time updates, or over the last one when that differs by more than a tenth (the
    // rate changed). Capped at 20: a server catching up runs faster for a moment, and counting that would run ahead of it.
    private double measureTickRate() {
        int last = timeUpdates - 1;
        double overall = rate(0, last);
        double latest = rate(last - 1, last);
        double tickRate = Math.abs(latest - overall) > overall / 10 ? latest : overall;

        // A healthy server ticks once per client tick, the difference is how the time updates were delayed
        return tickRate >= 19.5 ? 20 : Math.max(tickRate, 1);
    }

    private double rate(int from, int to) {
        double seconds = (arrivals[to] - arrivals[from]) / 1e9;
        if (seconds <= 0) return 20;
        return Math.min((updateTicks[to] - updateTicks[from]) / seconds, 20);
    }

    public float getTickRate() {
        if (!Utils.canUpdate()) return 0;
        if (System.currentTimeMillis() - timeGameJoined < 4000) return 20;

        int numTicks = 0;
        float sumTickRates = 0.0f;
        for (float tickRate : tickRates) {
            if (tickRate > 0) {
                sumTickRates += tickRate;
                numTicks++;
            }
        }
        return sumTickRates / numTicks;
    }

    public float getTimeSinceLastTick() {
        long now = System.currentTimeMillis();
        if (now - timeGameJoined < 4000) return 0;
        return (now - timeLastTimeUpdate) / 1000f;
    }

    /**
     * A count of server ticks that advances with the server's tick rate, once per client tick, and stops while the
     * server stalls. It never goes back. Differences between two readings are server ticks between two packets sent
     * at those times.
     */
    public double getServerTick() {
        return serverTick;
    }

    /**
     * Server ticks per second over the last few seconds, 20 for a server ticking normally.
     */
    public double getServerTickRate() {
        return serverTickRate;
    }

    /**
     * Seconds since the next time update was due, 0 while it isn't.
     */
    public float getTimeOverdue() {
        if (timeUpdates == 0) return getTimeSinceLastTick();

        double due = TICKS_PER_UPDATE / serverTickRate;
        double since = (System.nanoTime() - arrivals[timeUpdates - 1]) / 1e9;
        return (float) Math.max(since - due, 0);
    }

    /**
     * Round trip to the server, from the ping it reports, in its ticks.
     */
    public double getPingTicks(int pingMs) {
        return pingMs / 1000.0 * serverTickRate;
    }
}
