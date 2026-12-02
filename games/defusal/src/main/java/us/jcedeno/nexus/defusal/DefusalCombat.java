package us.jcedeno.nexus.defusal;

import java.util.SplittableRandom;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.util.Vector;

final class DefusalCombat {
    private final DefusalMatch match;
    private final SplittableRandom random = new SplittableRandom();
    private Player victim;
    private Player shooter;
    private boolean headshot;

    DefusalCombat(DefusalMatch match) { this.match = match; }

    void fire(Player player) {
        var loadout = match.loadout(player);
        var weapon = match.rules().weapons().get(loadout.weapon());
        if (!loadout.fire(weapon, match.clock())) {
            if (loadout.ammo() == 0) match.reload(player);
            return;
        }
        match.interrupt(player);
        var eye = player.getEyeLocation();
        var aim = ShotTrace.direction(eye.getDirection(), weapon.spread(), loadout.burst() * weapon.recoil(), random);
        var world = eye.getWorld();
        var start = eye.toVector();
        var wall = world.rayTraceBlocks(eye, aim, weapon.range(), FluidCollisionMode.NEVER, true);
        double reach = wall == null ? weapon.range() : wall.getHitPosition().distance(start);
        var targets = world.getPlayers().stream().filter(target -> !target.equals(player) && match.living(target))
            .map(target -> new ShotTrace.Target(target.getUniqueId(), target.getBoundingBox(),
                target.getEyeLocation().getY() - .19)).toList();
        var hit = ShotTrace.first(start, aim, reach, targets);
        var muzzle = start.clone().add(aim.clone().multiply(.7));
        world.spawnParticle(Particle.CRIT, muzzle.getX(), muzzle.getY(), muzzle.getZ(), 2, .04, .04, .04, .02);
        world.playSound(eye, Sound.ENTITY_FIREWORK_ROCKET_BLAST, .8f, 1.6f);
        if (hit == null) return;
        Player target = match.player(hit.player());
        if (target == null || match.teammates(player, target)) return;
        apply(player, target, hit.headshot(), weapon.damage() * (hit.headshot() ? weapon.headMultiplier() : 1));
    }

    private void apply(Player source, Player target, boolean head, double damage) {
        var cause = DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(source).withDirectEntity(source).build();
        shooter = source;
        victim = target;
        headshot = head;
        Vector previousVelocity = target.getVelocity();
        try {
            // Weapon cadence is authoritative even when multiple attackers hit in the same server tick.
            target.setNoDamageTicks(0);
            target.damage(damage, cause);
            if (!target.isDead()) target.setVelocity(previousVelocity);
        } finally {
            shooter = null;
            victim = null;
            headshot = false;
        }
    }

    boolean allowed(EntityDamageEvent event) {
        return victim == event.getEntity() && shooter == event.getDamageSource().getCausingEntity();
    }

    boolean headshot(Player dead, Player killer) { return dead == victim && killer == shooter && headshot; }
}
