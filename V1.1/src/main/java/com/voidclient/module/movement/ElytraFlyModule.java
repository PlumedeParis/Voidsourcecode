package com.voidclient.module.movement;

import com.voidclient.module.Category;
import com.voidclient.module.Module;
import com.voidclient.module.Risk;
import com.voidclient.module.setting.BooleanSetting;
import com.voidclient.module.setting.ModeSetting;
import com.voidclient.module.setting.NumberSetting;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.util.math.Vec3d;

/**
 * Elytra Fly: fly fast with an elytra without fireworks.
 * <ul>
 *     <li>Control: fly in the direction you look at a constant speed; stop (hover) when no key
 *     is held. Jump/sneak move straight up/down (both modes).</li>
 *     <li>Boost: keeps vanilla gliding physics but accelerates you along your look direction
 *     while you hold forward, like an endless firework.</li>
 * </ul>
 * ⚠ DETECTABLE: speeds without fireworks are impossible in vanilla; servers rubber-band
 * ("moved too quickly") and anti-cheats flag it.
 * <p>
 * Server Limit: most servers cap how fast you may move and pull you back ("setback") when you
 * go faster. Flying into setbacks is slower than flying just under the cap, so with Server
 * Limit on, every setback during flight lowers the target speed to 90% of the speed you had,
 * and after a while without setbacks it probes 3% higher again. The result settles just under
 * the server's real limit and is remembered per server (config/voidclient/elytra_limits.json).
 * It never goes above Max Speed and does not try to get around the limit.
 */
public class ElytraFlyModule extends Module {
    private final ModeSetting mode = add(new ModeSetting("Mode", "Control: direct flight with hover. Boost: accelerate vanilla gliding.", "Control", "Control", "Boost"));
    private final NumberSetting speed = add(new NumberSetting("Max Speed", "Maximum speed in blocks per second (vanilla firework flight is ~33).", 80, 5, 500, 1));
    private final NumberSetting verticalSpeed = add(new NumberSetting("Vertical Speed", "Up/down speed with jump/sneak; the \\elytra autopilot also climbs over terrain at least this fast.", 30, 1, 200, 1));
    private final NumberSetting acceleration = add(new NumberSetting("Acceleration", "Boost added per tick, in blocks/s (Boost mode).", 5, 0.2, 50, 0.1)
            .visibleWhen(() -> mode.is("Boost")));
    private final BooleanSetting hover = add(new BooleanSetting("Hover", "Stay in place when no movement key is held (Control mode).", true)
            .visibleWhen(() -> mode.is("Control")));
    private final BooleanSetting autoTakeoff = add(new BooleanSetting("Auto Takeoff", "Open the elytra automatically when you start falling.", true));
    private final ModeSetting camera = add(new ModeSetting("Autopilot Camera", "How \\elytra turns your view. Smooth: eases towards the flight direction. Instant: snaps. Free Look: you keep control of the camera.",
            "Smooth", "Smooth", "Instant", "Free Look"));
    private final NumberSetting smoothness = add(new NumberSetting("Smoothness", "How softly the autopilot camera turns (higher = softer).", 0.75, 0.1, 0.95, 0.05)
            .visibleWhen(() -> camera.is("Smooth")));
    private final BooleanSetting serverLimit = add(new BooleanSetting("Server Limit", "Find the server's speed limit from its setbacks and fly just under it (remembered per server).", true));
    private final NumberSetting probeSeconds = add(new NumberSetting("Probe After", "Seconds of flight without a setback before trying 3% faster.", 15, 5, 120, 5)
            .visibleWhen(serverLimit::get));
    private final BooleanSetting elytraSwap = add(new BooleanSetting("Elytra Swap", "Autopilot: put on a fresh elytra from your inventory before the worn one breaks (or land if there is none).", true));

    public ElytraFlyModule() {
        super("Elytra Fly", "Fly fast with an elytra, no fireworks needed. Look where you want to go.", Category.MOVEMENT);
        setRisk(Risk.DETECTABLE, "Elytra speeds without fireworks are impossible in vanilla: servers rubber-band you and anti-cheats flag it.");
    }

    // ------------------------------------------------------------------ server limit

    private static final java.nio.file.Path LIMITS = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir()
            .resolve("voidclient").resolve("elytra_limits.json");
    private static final java.util.Map<String, Double> LEARNED = new java.util.HashMap<>();
    private static boolean limitsLoaded;
    private final double[] recent = new double[10];
    private int recentIndex, recentCount;
    private Vec3d lastPos;
    private int calmTicks, setbacks;
    private long lastSetback;

    private static String serverKey() {
        var mc = net.minecraft.client.MinecraftClient.getInstance();
        var entry = mc.getCurrentServerEntry();
        return entry != null ? entry.address.toLowerCase(java.util.Locale.ROOT) : "singleplayer";
    }

    private static void loadLimits() {
        if (limitsLoaded) return;
        limitsLoaded = true;
        var json = com.voidclient.config.JsonFiles.read(LIMITS);
        if (json != null && json.isJsonObject()) {
            for (var e : json.getAsJsonObject().entrySet()) {
                try {
                    LEARNED.put(e.getKey(), e.getValue().getAsDouble());
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private static void saveLimits() {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        LEARNED.forEach(o::addProperty);
        com.voidclient.config.JsonFiles.write(LIMITS, o);
    }

    /** The speed limit learned for this server, or -1 when none is known yet. */
    public double learnedLimit() {
        loadLimits();
        return LEARNED.getOrDefault(serverKey(), -1.0);
    }

    /** Forgets this server's learned limit (\\elytra limit reset). */
    public void resetLimit() {
        loadLimits();
        LEARNED.remove(serverKey());
        saveLimits();
    }

    /** Average horizontal+vertical speed over the last half second of gliding, in blocks/s. */
    private double recentSpeed() {
        if (recentCount == 0) return -1;
        double sum = 0;
        for (int i = 0; i < recentCount; i++) sum += recent[i];
        return sum / recentCount * 20;
    }

    /**
     * From the network hook: the server moved us from {@code before} to {@code after}. Only counts
     * while gliding and when the jump is short (a real setback, not a /tp or a portal).
     */
    public void onSetback(Vec3d before, Vec3d after) {
        var p = mc.player;
        if (!isEnabled() || !serverLimit.get() || p == null || !p.isGliding()) return;
        if (before.squaredDistanceTo(after) > 64 * 64) return; // teleport, not a setback
        double flying = recentSpeed();
        if (flying < 10) return; // too slow to be the speed check
        long now = System.currentTimeMillis();
        if (now - lastSetback < 1500) return; // one setback burst = one step down
        lastSetback = now;
        setbacks++;
        loadLimits();
        double current = Math.min(speed.get(), LEARNED.getOrDefault(serverKey(), speed.get()));
        double next = Math.max(10, Math.min(current, flying) * 0.9);
        LEARNED.put(serverKey(), next);
        saveLimits();
        calmTicks = 0;
        recentCount = 0;
        com.voidclient.util.Notifications.info(String.format("Elytra Fly: server limit ~%.0f b/s", next));
    }

    /** Max speed in blocks per second (the learned server limit when lower), also used by the \elytra autopilot. */
    public double maxSpeed() {
        if (!serverLimit.get()) return speed.get();
        double limit = learnedLimit();
        return limit > 0 ? Math.min(speed.get(), limit) : speed.get();
    }

    private void trackSpeed() {
        var p = mc.player;
        Vec3d pos = p.getEntityPos();
        if (p.isGliding() && lastPos != null) {
            double d = pos.distanceTo(lastPos);
            if (d < 30) {
                recent[recentIndex] = d;
                recentIndex = (recentIndex + 1) % recent.length;
                recentCount = Math.min(recent.length, recentCount + 1);
            }
            // probe a little higher after a calm stretch at the limit
            double limit = learnedLimit();
            if (serverLimit.get() && limit > 0 && limit < speed.get() && recentSpeed() > limit * 0.9
                    && ++calmTicks >= probeSeconds.get() * 20) {
                calmTicks = 0;
                LEARNED.put(serverKey(), Math.min(speed.get(), limit * 1.03));
                saveLimits();
            }
        } else if (!p.isGliding()) {
            recentCount = 0;
            calmTicks = 0;
        }
        lastPos = pos;
    }

    public String cameraMode() {
        return camera.get();
    }

    public double smoothness() {
        return smoothness.get();
    }

    public boolean elytraSwap() {
        return elytraSwap.get();
    }

    /** Up/down speed in blocks per second, also used by the \elytra autopilot to climb over terrain. */
    public double verticalSpeed() {
        return verticalSpeed.get();
    }

    @Override
    public void onTick() {
        trackSpeed();
        if (com.voidclient.util.ElytraAutopilot.isActive()) return; // the autopilot drives
        var player = mc.player;
        if (!player.isGliding()) {
            boolean wearingElytra = player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA);
            if (autoTakeoff.get() && wearingElytra && !player.isOnGround() && player.getVelocity().y < -0.1
                    && player.fallDistance > 1.5 && player.checkGliding()) {
                player.networkHandler.sendPacket(new ClientCommandC2SPacket(player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
            }
            return;
        }

        Vec3d look = player.getRotationVector();
        double max = maxSpeed() / 20.0;
        boolean forward = mc.options.forwardKey.isPressed();

        if (mode.is("Control")) {
            double up = 0;
            if (mc.options.jumpKey.isPressed()) up += verticalSpeed.get() / 20.0;
            if (mc.options.sneakKey.isPressed()) up -= verticalSpeed.get() / 20.0;
            if (forward) {
                player.setVelocity(look.x * max, look.y * max + up, look.z * max);
            } else if (mc.options.backKey.isPressed()) {
                player.setVelocity(-look.x * max * 0.5, up, -look.z * max * 0.5);
            } else if (hover.get()) {
                player.setVelocity(0, up, 0);
            }
        } else {
            Vec3d v = player.getVelocity();
            if (forward) {
                v = v.add(look.multiply(acceleration.get() / 20.0));
                double len = v.length();
                if (len > max) v = v.multiply(max / len);
            }
            // jump/sneak climb or dive without having to pitch up/down
            double vertical = verticalSpeed.get() / 20.0;
            if (mc.options.jumpKey.isPressed()) v = new Vec3d(v.x, Math.max(v.y, vertical), v.z);
            if (mc.options.sneakKey.isPressed()) v = new Vec3d(v.x, Math.min(v.y, -vertical), v.z);
            player.setVelocity(v);
        }
    }
}
