/*
 * This file is part of the Meteor Client distribution (https://github.com/MeteorDevelopment/meteor-client).
 * Copyright (c) Meteor Development.
 */

package meteordevelopment.meteorclient.utils.entity;

import it.unimi.dsi.fastutil.ints.Int2FloatMap;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.entity.EntityRemovedEvent;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.mixininterface.IServerboundInteractPacket;
import meteordevelopment.meteorclient.utils.PreInit;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.meteorclient.utils.world.TickRate;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.phys.Vec3;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static meteordevelopment.meteorclient.MeteorClient.mc;

/**
 * When the server counts a hit on a living entity. A hit that counts in full starts a hurt window of 10 ticks, inside
 * it the server only counts a bigger hit, and only by how much bigger it is (LivingEntity#hurtServer). A wither that
 * was just built takes no damage until its charge-up ends.
 * <p>
 * Times are in server ticks from {@link TickRate#getServerTick()}, for a packet sent now: our own hits count from when
 * they were sent, anyone else's from when their damage event arrived, less our ping.
 */
public class HurtWindows {
    public static final int HURT_TICKS = 10;

    // Our own window ends where it was counted from (the clock moves in fractions of a tick), one we learnt of from a
    // damage event is only placed by our ping
    private static final double OWN_TOLERANCE = 0.1, OTHER_MARGIN = 1;
    // A hit that counts in full gets a damage event back within a round trip, else the server didn't count it
    private static final double CONFIRM_TICKS = 3;
    private static final double FORGET_TICKS = 40;
    private static final int CONFIRM_DELAYS = 8;
    private static final double CRYSTAL_RANGE_SQ = 12 * 12;
    // An explosion is a crystal's when it is centred on where the crystal was
    private static final double BLAST_MATCH_SQ = 0.1 * 0.1;
    private static final double HEALTH_RANGE_SQ = 16 * 16;

    private static final Int2ObjectMap<Window> windows = new Int2ObjectOpenHashMap<>();
    // Our hits that we stopped waiting for, by entity: their damage event may still come
    private static final Int2ObjectMap<Window> lateHits = new Int2ObjectOpenHashMap<>();
    // Damage events and explosions in the order they arrived
    private static final Queue<Received> received = new ConcurrentLinkedQueue<>();
    // Health of the living entities near us as of the last tick, before the packets handled since then
    private static final Int2FloatMap lastHealths = new Int2FloatOpenHashMap();
    // Ticks from sending our last few hits that counted in full to their damage events, and the server's tick rate then:
    // the same round trip is fewer ticks while it runs slower
    private static final double[] confirmDelays = new double[CONFIRM_DELAYS];
    private static int confirmDelayCount, nextConfirmDelay;
    private static double confirmDelayRate;

    public enum State {
        /**
         * A hit sent now counts in full.
         */
        Open,
        /**
         * A hit sent now counts by how much it is bigger than the hit that started the window.
         */
        TopUp,
        /**
         * A hit sent now does nothing.
         */
        Closed,
        /**
         * A wither charging up after it was built, a hit sent now does nothing.
         */
        ChargeUp
    }

    private HurtWindows() {
    }

    @PreInit
    public static void init() {
        MeteorClient.EVENT_BUS.subscribe(HurtWindows.class);
    }

    /**
     * What happens to a hit doing this much damage, after armor, sent now.
     */
    public static State getState(LivingEntity entity, float damage) {
        if (chargeUpTicks(entity) > 0) return State.ChargeUp;

        Window window = windows.get(entity.getId());
        if (window == null || window.ticksLeft() <= 0) return State.Open;
        return damage > window.lastHurt ? State.TopUp : State.Closed;
    }

    /**
     * How much of a hit doing this much damage, after armor, sent now counts.
     */
    public static float getCountedDamage(LivingEntity entity, float damage) {
        return switch (getState(entity, damage)) {
            case Open -> damage;
            case TopUp -> damage - windows.get(entity.getId()).lastHurt;
            case Closed, ChargeUp -> 0;
        };
    }

    /**
     * Damage after armor of our hit that the server hasn't answered yet, 0 if there is none. It counts in full, and the
     * health the client has doesn't show it yet.
     */
    public static float getUnansweredDamage(LivingEntity entity) {
        Window window = windows.get(entity.getId());
        return window != null && window.isPending() ? window.lastHurt : 0;
    }

    /**
     * Server ticks until a hit sent then counts in full, 0 if it would now.
     */
    public static double getTicksUntilOpen(LivingEntity entity) {
        Window window = windows.get(entity.getId());
        double hurt = window == null ? 0 : window.ticksLeft();
        return Math.max(Math.max(hurt, chargeUpTicks(entity)), 0);
    }

    private static double chargeUpTicks(LivingEntity entity) {
        if (!(entity instanceof WitherBoss wither) || wither.getInvulnerableTicks() <= 0) return 0;

        // The server counts down while the hit travels, less one tick for how its ticks line up with ours
        double travel = Math.max(Math.floor(pingTicks()) - 1, 0);
        return Math.max(wither.getInvulnerableTicks() - travel, 0);
    }

    private static double pingTicks() {
        return TickRate.INSTANCE.getPingTicks(PlayerUtils.getPing());
    }

    // The fastest of our last hits from sending to their damage event, 0 before there is one. The ping the server
    // reports is 0 until it has measured it.
    private static double fastestConfirmDelay() {
        if (confirmDelayCount == 0) return 0;

        double fastest = Double.MAX_VALUE;
        for (int i = 0; i < confirmDelayCount; i++) fastest = Math.min(fastest, confirmDelays[i]);
        return fastest;
    }

    private static double now() {
        return TickRate.INSTANCE.getServerTick();
    }

    // Our hits

    @EventHandler
    private static void onPacketSent(PacketEvent.Sent event) {
        if (!(event.packet instanceof ServerboundInteractPacket packet)) return;

        IServerboundInteractPacket interact = (IServerboundInteractPacket) packet;
        if (!interact.meteor$isAttack()) return;

        // Sent before the client attacks, so the attack strength is still what the server will use. The client's attack
        // damage attribute leaves out the weapon, so the weapon is passed.
        Entity entity = interact.meteor$getEntity();
        if (entity instanceof LivingEntity living) onHit(living, DamageUtils.getAttackDamage(mc.player, living, mc.player.getMainHandItem()), null);
        else if (entity instanceof EndCrystal crystal) {
            for (Entity e : mc.level.entitiesForRendering()) {
                if (!(e instanceof LivingEntity living) || e == mc.player || !e.isAlive()) continue;
                if (e.distanceToSqr(crystal) > CRYSTAL_RANGE_SQ) continue;

                float damage = DamageUtils.crystalDamage(living, crystal.position());
                if (damage > 0) onHit(living, damage, crystal.position());
            }
        }
    }

    private static void onHit(LivingEntity entity, float damage, Vec3 blast) {
        Window window = windows.get(entity.getId());

        switch (getState(entity, damage)) {
            case Open -> {
                Window opened = new Window(now(), damage, true);
                opened.confirmBy = now() + Math.max(pingTicks(), fastestConfirmDelay()) + CONFIRM_TICKS;
                opened.previous = window;
                opened.blast = blast;
                windows.put(entity.getId(), opened);
            }
            case TopUp -> window.lastHurt = damage;
            case Closed, ChargeUp -> {
            }
        }
    }

    // Damage events, sent for every hit that counts in full. The server sends an explosion to the players near it after
    // the damage events of everything it hit, so by then a crystal break's targets without one took nothing.

    private sealed interface Received permits DamageEvent, Explosion {
    }

    private record DamageEvent(int entity, int cause) implements Received {
    }

    private record Explosion(Vec3 center) implements Received {
    }

    @EventHandler
    private static void onReceivePacket(PacketEvent.Receive event) {
        // Received on the network thread, handled on the client thread
        if (event.packet instanceof ClientboundDamageEventPacket packet) {
            received.add(new DamageEvent(packet.entityId(), packet.sourceCauseId()));
        } else if (event.packet instanceof ClientboundExplodePacket packet) {
            received.add(new Explosion(packet.center()));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST + 50)
    private static void onTick(TickEvent.Pre event) {
        if (mc.level == null || mc.player == null) {
            received.clear();
            lastHealths.clear();
            return;
        }

        double now = now();

        for (Received next; (next = received.poll()) != null; ) {
            switch (next) {
                case DamageEvent damage -> onDamageEvent(damage, now);
                case Explosion explosion -> onExplosion(explosion);
            }
        }

        for (var it = windows.int2ObjectEntrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            Window window = entry.getValue();

            // Our hit hasn't come back as a damage event, it didn't start a window unless one still comes
            if (window.isPending() && now > window.confirmBy) {
                if (window.confirmBy != Double.NEGATIVE_INFINITY) lateHits.put(entry.getIntKey(), window);
                if (window.previous == null) it.remove();
                else entry.setValue(window.previous);
                continue;
            }

            if (!window.isPending() && now - window.start > FORGET_TICKS) {
                it.remove();
                continue;
            }

            // Someone else's hit: what it took is how far the health dropped
            if (!window.own && mc.level.getEntity(entry.getIntKey()) instanceof LivingEntity entity) {
                float taken = window.healthBefore - EntityUtils.getTotalHealth(entity);
                if (taken > 0 && (Float.isNaN(window.lastHurt) || taken > window.lastHurt)) window.lastHurt = taken;
            }
        }

        lateHits.values().removeIf(window -> now - window.start > FORGET_TICKS);

        lastHealths.clear();
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity instanceof LivingEntity living && entity != mc.player && entity.distanceToSqr(mc.player) <= HEALTH_RANGE_SQ) {
                lastHealths.put(entity.getId(), EntityUtils.getTotalHealth(living));
            }
        }
    }

    private static void onDamageEvent(DamageEvent damage, double now) {
        if (!(mc.level.getEntity(damage.entity()) instanceof LivingEntity entity)) return;

        Window window = windows.get(entity.getId());
        if (damage.cause() == mc.player.getId()) {
            if (window != null && window.isPending()) {
                confirm(window, now);
                return;
            }

            // Our hit that came back after we stopped waiting for it
            Window late = lateHits.remove(entity.getId());
            if (late != null) {
                confirm(late, now);
                windows.put(entity.getId(), late);
                return;
            }
        }

        // Someone else's hit, it started a window a round trip before we heard of it. The client has applied the
        // health it took by now.
        Window opened = new Window(now - pingTicks(), Float.NaN, false);
        opened.healthBefore = lastHealths.getOrDefault(entity.getId(), EntityUtils.getTotalHealth(entity));
        windows.put(entity.getId(), opened);
    }

    private static void confirm(Window window, double now) {
        window.confirmBy = Double.NaN;
        window.previous = null;
        window.blast = null;
        window.start += confirmLateness(now - window.start);
    }

    // The crystal broke and every damage event of its explosion is in: what our break hit without one didn't count
    private static void onExplosion(Explosion explosion) {
        lateHits.values().removeIf(window -> window.blast != null && window.blast.distanceToSqr(explosion.center()) <= BLAST_MATCH_SQ);

        for (var entry : windows.int2ObjectEntrySet()) {
            Window window = entry.getValue();
            if (!window.isPending() || window.blast == null || window.blast.distanceToSqr(explosion.center()) > BLAST_MATCH_SQ) continue;

            if (window.previous == null) window.confirmBy = Double.NEGATIVE_INFINITY;
            else entry.setValue(window.previous);
        }
    }

    // How much later than our fastest hits this one came back. The fastest were taken by the server in the first tick
    // after they arrived; one that arrived just after a tick began waits a tick longer, and so does its window. Hits from
    // before the server's tick rate changed by more than a tenth don't compare.
    private static double confirmLateness(double delay) {
        double rate = TickRate.INSTANCE.getServerTickRate();
        if (Math.abs(rate - confirmDelayRate) > confirmDelayRate / 10) {
            confirmDelayCount = nextConfirmDelay = 0;
            confirmDelayRate = rate;
        }

        double fastest = delay;
        for (int i = 0; i < confirmDelayCount; i++) fastest = Math.min(fastest, confirmDelays[i]);

        confirmDelays[nextConfirmDelay] = delay;
        nextConfirmDelay = (nextConfirmDelay + 1) % CONFIRM_DELAYS;
        if (confirmDelayCount < CONFIRM_DELAYS) confirmDelayCount++;

        return delay - fastest;
    }

    @EventHandler
    private static void onEntityRemoved(EntityRemovedEvent event) {
        windows.remove(event.entity.getId());
        lateHits.remove(event.entity.getId());
    }

    @EventHandler
    private static void onGameJoined(GameJoinedEvent event) {
        windows.clear();
        lateHits.clear();
        lastHealths.clear();
        confirmDelayCount = nextConfirmDelay = 0;
    }

    @EventHandler
    private static void onGameLeft(GameLeftEvent event) {
        windows.clear();
        lateHits.clear();
        lastHealths.clear();
    }

    private static class Window {
        private double start;
        private final boolean own;
        private float lastHurt;
        private float healthBefore = Float.NaN;
        // Our hit until its damage event arrives, and the window it replaced
        private double confirmBy = Double.NaN;
        private Window previous;
        // Where the crystal was, when it was a crystal break
        private Vec3 blast;

        private Window(double start, float lastHurt, boolean own) {
            this.start = start;
            this.lastHurt = lastHurt;
            this.own = own;
        }

        private double ticksLeft() {
            return start + HURT_TICKS + (own ? -OWN_TOLERANCE : OTHER_MARGIN) - now();
        }

        private boolean isPending() {
            return !Double.isNaN(confirmBy);
        }
    }
}
