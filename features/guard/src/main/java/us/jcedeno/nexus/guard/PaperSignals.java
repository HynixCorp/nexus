package us.jcedeno.nexus.guard;

import io.papermc.paper.event.packet.ClientTickEndEvent;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerRiptideEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

final class PaperSignals implements Listener {
    private final GuardPlugin guard;
    private final java.util.function.LongSupplier clock;

    PaperSignals(GuardPlugin guard) { this(guard, () -> System.nanoTime() / 1_000_000); }

    PaperSignals(GuardPlugin guard, java.util.function.LongSupplier clock) {
        this.guard = guard;
        this.clock = clock;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) { guard.exempt(event.getPlayer().getUniqueId(), guard.policy.grace); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void velocity(PlayerVelocityEvent event) { guard.impulse(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void knockback(io.papermc.paper.event.entity.EntityKnockbackEvent event) {
        if (event.getEntity() instanceof Player p) guard.impulse(p);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawn(org.bukkit.event.player.PlayerRespawnEvent e) {
        guard.exempt(e.getPlayer().getUniqueId(), guard.policy.grace);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void riptide(PlayerRiptideEvent event) { guard.impulse(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player p) guard.impulse(p);
    }

    @EventHandler
    public void clientTick(ClientTickEndEvent event) {
        var p = event.getPlayer();
        var s = guard.observe(p);
        if (s == null) return;
        long now = clock.getAsLong();
        if (s.lastPacketMillis >= 0 && now - s.lastPacketMillis > guard.policy.maxTick + p.getPing()) {
            guard.exempt(p.getUniqueId(), guard.policy.recovery);
            return;
        }
        s.lastPacketMillis = now;
        s.lastPacket = guard.tick;
        double rate = s.clock.record(now);
        if (rate >= 0) guard.check(p, s, Check.TIMER, () -> rate);
    }

    private static double attribute(Player p, Attribute which, double fallback) {
        var attribute = p.getAttribute(which);
        return attribute == null ? fallback : attribute.getValue();
    }

    private boolean assisted(Player p) {
        return p.getAllowFlight() || p.isFlying() || p.isInsideVehicle() || p.isGliding() || p.isRiptiding()
            || p.isInWaterOrBubbleColumn() || p.isInLava() || p.isClimbing() || p.isInPowderedSnow()
            || p.hasPotionEffect(PotionEffectType.LEVITATION) || p.hasPotionEffect(PotionEffectType.SLOW_FALLING)
            || p.hasPotionEffect(PotionEffectType.JUMP_BOOST) || p.getInventory().getItemInMainHand().getType() == Material.MACE;
    }

    void motionTick(Player p, Observations s) {
        var pos = p.getLocation();
        if (assisted(p)) guard.impulse(p);
        double dy = pos.getY() - s.previousY;
        double horizontal = Math.hypot(pos.getX() - s.previousX, pos.getZ() - s.previousZ);
        boolean grounded = p.isOnGround();
        boolean previousGround = s.wasGround;
        s.wasGround = grounded;
        s.previousX = pos.getX();
        s.previousY = pos.getY();
        s.previousZ = pos.getZ();
        if (!Double.isFinite(dy) || guard.motionExempt(p) || guard.tick - s.lastPacket > 2) {
            s.hovering = 0;
            s.descent = s.movement = 0;
            return;
        }
        s.movement = horizontal;
        guard.check(p, s, Check.SPEED, () -> horizontal / Math.max(1, attribute(p, Attribute.MOVEMENT_SPEED, .1) / .1));
        if (grounded && previousGround && dy > 0) {
            guard.check(p, s, Check.STEP, () -> dy - Math.max(0, attribute(p, Attribute.STEP_HEIGHT, .6) - .6));
        }
        guard.check(p, s, Check.HOVER, () -> {
            boolean unsupported = !grounded && Math.abs(dy) < .004 && !p.collidesAt(pos.clone().subtract(0, .65, 0));
            s.hovering = unsupported ? s.hovering + 1 : 0;
            return s.hovering;
        });
        guard.check(p, s, Check.NO_FALL, () -> {
            s.descent = dy < 0 && !p.collidesAt(pos.clone().subtract(0, .65, 0)) ? s.descent - dy : 0;
            return grounded ? s.descent : 0;
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void attack(PrePlayerAttackEntityEvent e) {
        var p = e.getPlayer();
        if (!(e.getAttacked() instanceof Player target) || !e.willAttack()) return;
        var s = guard.observe(p);
        if (s == null) return;
        var eye = p.getEyeLocation();
        var box = target.getBoundingBox().expand(Math.min(.8, (p.getPing() + (double)target.getPing()) * .002));
        var point = nearest(eye, box);
        if (!guard.motionExempt(p) && !guard.motionExempt(target) && !assisted(p) && !assisted(target)
                && target.getPing() <= guard.policy.maxPing) {
            guard.check(p, s, Check.REACH, () -> point.length() - attribute(p, Attribute.ENTITY_INTERACTION_RANGE, 3));
            if (point.lengthSquared() > 1) guard.check(p, s, Check.AIM, () -> Math.toDegrees(eye.getDirection().angle(point)));
        }
        double rate = s.attacks.record(clock.getAsLong());
        if (rate >= 0) {
            guard.check(p, s, Check.ATTACK_RATE, () -> rate);
            guard.check(p, s, Check.AUTOCLICK, () -> s.attacks.spread <= guard.policy.regularSpreadMs ? rate : 0);
        }
        int targets = s.victims.add(guard.tick, target.getEntityId());
        if (targets >= 0) guard.check(p, s, Check.MULTI_TARGET, () -> targets);
    }

    static Vector nearest(Location eye, BoundingBox box) {
        return new Vector(Math.clamp(eye.getX(), box.getMinX(), box.getMaxX()) - eye.getX(),
            Math.clamp(eye.getY(), box.getMinY(), box.getMaxY()) - eye.getY(),
            Math.clamp(eye.getZ(), box.getMinZ(), box.getMaxZ()) - eye.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void dig(BlockDamageEvent e) {
        var s = guard.observe(e.getPlayer());
        if (s == null) return;
        s.digKey = e.getBlock().getBlockKey();
        s.digSpeed = e.getInstaBreak() ? 1 : e.getBlock().getBreakSpeed(e.getPlayer());
        s.digTick = guard.tick;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void abort(BlockDamageAbortEvent e) {
        var s = guard.observe(e.getPlayer());
        if (s != null) s.digTick = -1;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent e) {
        var p = e.getPlayer();
        var s = guard.observe(p);
        if (s == null) return;
        Block b = e.getBlock();
        double speed = b.getBreakSpeed(p);
        if (speed > 0 && speed < 1) {
            int blocks = s.broken.add(guard.tick, b.getBlockKey());
            if (blocks >= 0) guard.check(p, s, Check.NUKER, () -> blocks);
            if (s.digTick >= 0 && b.getBlockKey() == s.digKey && s.digSpeed > 0) {
                guard.check(p, s, Check.FAST_BREAK, () -> .65 / Math.max(speed, s.digSpeed) - (guard.tick - s.digTick + 1));
            }
        }
        s.digTick = -1;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent e) {
        var p = e.getPlayer();
        var s = guard.observe(p);
        if (s == null) return;
        long now = clock.getAsLong();
        double rate = s.places.record(now);
        if (rate >= 0) guard.check(p, s, Check.FAST_PLACE, () -> rate);
        var pos = p.getLocation();
        if (!guard.motionExempt(p) && s.movement > .12 && !p.isSneaking() && pos.getPitch() < 15
            && e.getBlock().getY() < pos.getBlockY() && e.getBlock().getLocation().add(.5, 1, .5).distanceSquared(pos) < 3) {
            double bridging = s.scaffold.record(now);
            if (bridging >= 0) guard.check(p, s, Check.SCAFFOLD, () -> bridging);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void click(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() == null
            || e.getView().getType() == InventoryType.CRAFTING || e.getView().getType() == InventoryType.CREATIVE) return;
        var s = guard.observe(p);
        if (s == null || guard.motionExempt(p)) return;
        var input = p.getCurrentInput();
        guard.check(p, s, Check.INVENTORY, () -> (input.isForward() || input.isBackward() || input.isLeft() || input.isRight())
            ? s.movement : 0);
    }
}
