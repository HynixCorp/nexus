package us.jcedeno.nexus.kitpvp;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.HitHistory;

final class Combat {
    static final class Fighter {
        final Player player;
        Arena.Room room;
        String kit;
        UUID life;
        long protectedUntil;
        long combatUntil;
        boolean dropped;
        boolean moving;
        int kills;
        int deaths;
        int streak;
        int best;
        long eventWindow = Long.MIN_VALUE;
        long nextProfileRead;
        Map<String, Long> mastery = Map.of();

        Fighter(Player player, Arena.Room room, String kit) {
            this.player = player;
            this.room = room;
            this.kit = kit;
        }

        UUID id() { return player.getUniqueId(); }
        boolean tagged(long tick) { return life != null && tick < combatUntil; }
        boolean ready(long tick) { return life != null && !moving && dropped && tick >= protectedUntil; }
    }

    record Death(Fighter victim, Fighter killer, List<Fighter> assists, boolean rewarded, boolean bountyClaimed) {}
    private record Pair(UUID killer, UUID victim) {}

    private final HitHistory hits;
    private final Map<UUID, Fighter> lives = new HashMap<>();
    private final Map<Pair, Long> creditedUntil = new HashMap<>();
    private final long combatTicks;
    private final long cooldownTicks;
    private final int bountyThreshold;

    Combat(KitRules rules) {
        combatTicks = 20L * rules.combatSeconds();
        cooldownTicks = 20L * rules.opponentSeconds();
        bountyThreshold = rules.streaks().bountyThreshold();
        hits = new HitHistory(combatTicks);
    }

    void begin(Fighter fighter) {
        end(fighter);
        fighter.life = UUID.randomUUID();
        lives.put(fighter.life, fighter);
        fighter.dropped = false;
        fighter.eventWindow = Long.MIN_VALUE;
        fighter.streak = 0;
    }

    void hit(Fighter attacker, Fighter victim, long tick) {
        if (attacker == victim || attacker.life == null || victim.life == null) return;
        hits.record(victim.id(), attacker.life, tick);
        attacker.combatUntil = tick + combatTicks;
        victim.combatUntil = tick + combatTicks;
    }

    Death death(Fighter victim, long tick) {
        var contributors = hits.consume(victim.id(), tick).stream().map(lives::get)
            .filter(fighter -> fighter != null && fighter.room.equals(victim.room)).toList();
        boolean bounty = victim.streak >= bountyThreshold;
        victim.deaths++;
        victim.streak = 0;
        end(victim);
        if (contributors.isEmpty()) return new Death(victim, null, List.of(), false, false);
        var killer = contributors.getFirst();
        if (!claim(killer, victim, tick)) return new Death(victim, killer, List.of(), false, false);
        killer.kills++;
        killer.streak++;
        killer.best = Math.max(killer.best, killer.streak);
        var assists = contributors.subList(1, contributors.size()).stream()
            .filter(assistant -> claim(assistant, victim, tick)).toList();
        return new Death(victim, killer, assists, true, bounty);
    }

    Death logout(Fighter fighter, long tick) {
        if (fighter.tagged(tick)) return death(fighter, tick);
        end(fighter);
        return null;
    }

    void end(Fighter fighter) {
        if (fighter.life != null) lives.remove(fighter.life);
        fighter.life = null;
        fighter.combatUntil = 0;
        hits.consume(fighter.id(), Long.MAX_VALUE);
    }

    void prune(long tick) {
        creditedUntil.values().removeIf(deadline -> deadline <= tick);
    }

    private boolean claim(Fighter attacker, Fighter victim, long tick) {
        var pair = new Pair(attacker.id(), victim.id());
        if (creditedUntil.getOrDefault(pair, 0L) > tick) return false;
        creditedUntil.put(pair, tick + cooldownTicks);
        return true;
    }
}
