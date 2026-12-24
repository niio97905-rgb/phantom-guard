package dev.phantom.phantomguard;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;

import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Event driven checks. Every check is intentionally conservative: it only
 * flags repeated, clearly impossible behaviour so legitimate players do not
 * accumulate violation levels from lag spikes or teleports.
 */
public final class CheckListener implements Listener {
    private static final class FlightState {
        long riseStart;
        long hoverStart;
        double lastY;
        boolean hasLast;
    }

    private final PhantomGuardPlugin plugin;
    private final Map<UUID, FlightState> flightStates = new ConcurrentHashMap<>();

    public CheckListener(PhantomGuardPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null || from.getWorld() != to.getWorld()) {
            flightStates.remove(player.getUniqueId());
            return;
        }
        if (!plugin.canFlag(player) || player.isDead()) return;

        boolean exemptMovement = player.isInsideVehicle() || player.isGliding() || player.isFlying()
                || player.getAllowFlight() || player.isRiptiding();

        // --- Speed ---
        if (plugin.checkEnabled("speed") && !exemptMovement) {
            double dx = to.getX() - from.getX();
            double dz = to.getZ() - from.getZ();
            double horizontal = Math.sqrt(dx * dx + dz * dz);
            double allowed = plugin.config().getDouble("checks.speed.max-distance", 0.5);
            for (PotionEffect effect : player.getActivePotionEffects()) {
                if (effect.getType().equals(PotionEffectType.SPEED)) {
                    allowed += plugin.config().getDouble("checks.speed.potion-bonus", 0.12) * (effect.getAmplifier() + 1);
                }
            }
            // Teleports, portals and vehicle dismounts jump far more than any speed hack.
            if (horizontal > allowed && horizontal < 4.0) {
                plugin.flag(player, "speed", String.format("%.2f blocks in one move (max %.2f)", horizontal, allowed));
            }
        }

        // --- Fly ---
        if (plugin.checkEnabled("fly") && !exemptMovement) {
            long now = System.currentTimeMillis();
            FlightState state = flightStates.computeIfAbsent(player.getUniqueId(), id -> new FlightState());
            double dy = state.hasLast ? to.getY() - state.lastY : 0;
            state.lastY = to.getY();
            state.hasLast = true;

            if (!player.isOnGround() && dy > 0.02 && !player.isInWater()) {
                if (state.riseStart == 0) state.riseStart = now;
                long riseMs = now - state.riseStart;
                if (riseMs > plugin.config().getLong("checks.fly.max-rise-ms", 750)) {
                    plugin.flag(player, "fly", "rising in air for " + riseMs + "ms");
                    state.riseStart = now - 400;
                }
            } else {
                state.riseStart = 0;
            }

            boolean nearClimbable = isNearClimbable(player);
            if (!player.isOnGround() && !player.isInWater() && !nearClimbable && Math.abs(dy) < 0.002) {
                if (state.hoverStart == 0) state.hoverStart = now;
                long hoverMs = now - state.hoverStart;
                if (hoverMs > plugin.config().getLong("checks.fly.max-hover-ms", 4000)) {
                    plugin.flag(player, "fly", "hovering in air for " + hoverMs + "ms");
                    state.hoverStart = now - 2000;
                }
            } else {
                state.hoverStart = 0;
            }
        }
    }

    private boolean isNearClimbable(Player player) {
        Location loc = player.getLocation();
        Block feet = loc.getBlock();
        Block below = loc.clone().subtract(0, 1, 0).getBlock();
        for (Block block : new Block[]{feet, below, feet.getRelative(1, 0, 0), feet.getRelative(-1, 0, 0), feet.getRelative(0, 0, 1), feet.getRelative(0, 0, -1)}) {
            String type = block.getType().name();
            if (type.contains("LADDER") || type.contains("VINE") || type.contains("SCAFFOLDING")
                    || type.contains("POWDER_SNOW") || type.endsWith("_TRAPDOOR") || type.contains("FENCE")) {
                return true;
            }
        }
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player attacker)) return;
        Entity victim = event.getEntity();
        if (!(victim instanceof LivingEntity living)) return;
        if (!plugin.canFlag(attacker)) return;

        // --- Reach ---
        if (plugin.checkEnabled("reach")) {
            Location eye = attacker.getEyeLocation();
            BoundingBox box = living.getBoundingBox();
            double dx = Math.max(box.getMinX() - eye.getX(), Math.max(0, eye.getX() - box.getMaxX()));
            double dy = Math.max(box.getMinY() - eye.getY(), Math.max(0, eye.getY() - box.getMaxY()));
            double dz = Math.max(box.getMinZ() - eye.getZ(), Math.max(0, eye.getZ() - box.getMaxZ()));
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double max = plugin.config().getDouble("checks.reach.max-distance", 3.3);
            if (distance > max) {
                plugin.flag(attacker, "reach", String.format("%.2f blocks (max %.2f)", distance, max));
            }
        }

        // --- AutoClicker ---
        if (plugin.checkEnabled("autoclicker")) {
            Deque<Long> times = plugin.attackTimes(attacker.getUniqueId());
            long now = System.currentTimeMillis();
            times.addLast(now);
            while (!times.isEmpty() && now - times.peekFirst() > 1000L) {
                times.removeFirst();
            }
            int maxCps = plugin.config().getInt("checks.autoclicker.max-cps", 18);
            if (times.size() > maxCps) {
                plugin.flag(attacker, "autoclicker", times.size() + " CPS (max " + maxCps + ")");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.CREATIVE) return;
        if (!plugin.checkEnabled("nuker") || !plugin.canFlag(player)) return;

        Deque<Long> times = plugin.breakTimes(player.getUniqueId());
        long now = System.currentTimeMillis();
        times.addLast(now);
        while (!times.isEmpty() && now - times.peekFirst() > 1000L) {
            times.removeFirst();
        }
        int max = plugin.config().getInt("checks.nuker.max-blocks-per-second", 12);
        if (times.size() > max) {
            plugin.flag(player, "nuker", times.size() + " blocks/s (max " + max + ")");
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        flightStates.remove(id);
        plugin.clearPlayer(id);
    }
}
