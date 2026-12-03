package us.jcedeno.nexus.duels;

import java.util.*;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.StatDeltas;

/** Two fixed sides and one result identity for the entire best-of. */
final class DuelMatch {
    enum Phase { PREPARING, COUNTDOWN, FIGHTING, BETWEEN, ENDING }
    record Fighter(UUID id, String name) {
        static Fighter of(Player player) { return new Fighter(player.getUniqueId(), player.getName()); }
        PlayerRef ref() { return PlayerRef.newBuilder().setUuid(id.toString()).setName(name).build(); }
    }

    static final class Score {
        int hits, roundHits, combo, longestCombo, potions, launches, landed, kills, deaths;
        UUID lastOpponent;
        UUID lastAttacker;
        long lastDamaged;
        long lastHit;
        long lastTag;
    }

    final UUID id = UUID.randomUUID();
    final ArenaPool.Arena arena;
    final DuelRules.Kit kit;
    final DuelRules.Mutator mutator;
    final boolean ranked;
    final int bestOf;
    final List<List<Fighter>> sides;
    final Set<UUID> alive = new LinkedHashSet<>();
    final Set<UUID> viewers = new LinkedHashSet<>();
    final Map<UUID, Score> scores = new LinkedHashMap<>();
    final Map<UUID, List<Integer>> hotbars = new HashMap<>();
    final Map<UUID, InventoryView.Snapshot> snapshots = new LinkedHashMap<>();
    final Map<UUID, UUID> projectiles = new HashMap<>();
    final Set<UUID> rangedProjectiles = new HashSet<>();
    final Set<UUID> landedProjectiles = new HashSet<>();
    final Map<UUID, UUID> crystalOwners = new HashMap<>();
    final int[] rounds = new int[2];
    Phase phase = Phase.PREPARING;
    long deadline;
    long started = -1;
    int played;
    int winner = -1;

    DuelMatch(ArenaPool.Arena arena, DuelRules.Kit kit, DuelRules.Mutator mutator, boolean ranked,
              int bestOf, List<Fighter> first, List<Fighter> second) {
        if (first.isEmpty() || first.size() > 2 || first.size() != second.size())
            throw new IllegalArgumentException("Expected two sides of the same size (one or two fighters)");
        sides = List.of(List.copyOf(first), List.copyOf(second));
        for (var side : sides) for (var fighter : side) {
            if (scores.putIfAbsent(fighter.id(), new Score()) != null) throw new IllegalArgumentException("Duplicate fighter");
            viewers.add(fighter.id());
        }
        this.arena = arena;
        this.kit = kit;
        this.mutator = mutator;
        this.ranked = ranked;
        this.bestOf = bestOf;
    }

    int side(UUID player) {
        if (sides.getFirst().stream().anyMatch(fighter -> fighter.id().equals(player))) return 0;
        return scores.containsKey(player) ? 1 : -1;
    }

    List<Fighter> fighters() { return sides.stream().flatMap(List::stream).toList(); }

    void prepare() {
        alive.clear();
        alive.addAll(scores.keySet());
        snapshots.clear();
        projectiles.clear();
        rangedProjectiles.clear();
        landedProjectiles.clear();
        crystalOwners.clear();
        scores.values().forEach(score -> {
            score.roundHits = 0;
            score.combo = 0;
            score.lastOpponent = null;
            score.lastAttacker = null;
            score.lastHit = 0;
            score.lastTag = Long.MIN_VALUE / 2;
        });
    }

    boolean active(UUID player) { return phase == Phase.FIGHTING && alive.contains(player); }

    boolean opponents(UUID source, UUID target) {
        return active(source) && active(target) && side(source) != side(target);
    }

    void hit(UUID source, UUID target, long tick, int comboWindow) {
        Score hitter = scores.get(source);
        Score victim = scores.get(target);
        if (!target.equals(hitter.lastOpponent) || tick - hitter.lastHit > comboWindow) hitter.combo = 0;
        hitter.hits++;
        hitter.roundHits++;
        hitter.longestCombo = Math.max(hitter.longestCombo, ++hitter.combo);
        hitter.lastOpponent = target;
        hitter.lastHit = tick;
        victim.combo = 0;
        victim.lastAttacker = source;
        victim.lastDamaged = tick;
    }

    void eliminate(UUID player, UUID killer) {
        if (!alive.remove(player)) return;
        scores.get(player).deaths++;
        if (killer != null && side(killer) >= 0 && side(killer) != side(player)) scores.get(killer).kills++;
    }

    int aliveCount(int side) {
        return (int) sides.get(side).stream().filter(fighter -> alive.contains(fighter.id())).count();
    }

    int roundHits(int side) {
        return sides.get(side).stream().mapToInt(fighter -> scores.get(fighter.id()).roundHits).sum();
    }

    boolean scoreRound(int winningSide) {
        played++;
        if (winningSide >= 0 && ++rounds[winningSide] > bestOf / 2) {
            winner = winningSide;
            return true;
        }
        if (played == bestOf) {
            winner = rounds[0] == rounds[1] ? -1 : rounds[0] > rounds[1] ? 0 : 1;
            return true;
        }
        return false;
    }

    void landed(UUID projectile) {
        UUID owner = projectiles.get(projectile);
        if (owner != null && rangedProjectiles.contains(projectile) && landedProjectiles.add(projectile)) scores.get(owner).landed++;
    }

    MatchResult result(long now) {
        var result = MatchResult.newBuilder().setResultId(id.toString()).setGameType("duels")
            .setMode(ranked ? "ranked" : "casual").setDurationSeconds(Math.max(0, now - started) / 20);
        if (winner >= 0) sides.get(winner).forEach(player -> result.addWinners(player.ref()));
        for (Fighter player : fighters()) {
            result.addParticipants(player.ref());
            UUID uuid = player.id();
            Score score = scores.get(uuid);
            var deltas = StatDeltas.newBuilder().putDeltas("games_played", 1)
                .putDeltas("kills", score.kills).putDeltas("deaths", score.deaths)
                .putDeltas("wins", winner == side(uuid) ? 1 : 0);
            if (winner >= 0) deltas.putDeltas((winner == side(uuid) ? "wins_" : "losses_") + kit.id(), 1);
            result.putStats(uuid.toString(), deltas.build());
        }
        return result.build();
    }
}
