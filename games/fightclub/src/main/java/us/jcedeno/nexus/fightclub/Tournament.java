package us.jcedeno.nexus.fightclub;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/** Single-elimination draw. The adapter resolves each loss once, including withdrawals on a bye. */
final class Tournament {
    record Bout(int ring, UUID left, UUID right) {
        UUID opponent(UUID player) {
            if (left.equals(player)) return right;
            if (right.equals(player)) return left;
            throw new IllegalArgumentException("Player outside this bout");
        }
    }

    record Draw(List<Bout> bouts, Optional<UUID> bye) {}

    private final Set<UUID> contenders;
    private final Random random;
    private final Map<UUID, Integer> byes = new HashMap<>();
    private final Map<UUID, Integer> victories = new HashMap<>();
    private final Map<UUID, Bout> assignments = new HashMap<>();
    private final Map<UUID, Double> damage = new HashMap<>();
    private int round;

    Tournament(Collection<UUID> entrants, Random random) {
        this.contenders = new LinkedHashSet<>(entrants);
        this.random = random;
        if (contenders.size() != entrants.size()) throw new IllegalArgumentException("Duplicate entrants");
    }

    Draw draw() {
        if (!assignments.isEmpty() || contenders.size() < 2) throw new IllegalStateException("Cannot draw now");
        round++;
        damage.clear();
        var field = new ArrayList<>(contenders);
        Collections.shuffle(field, random);
        Optional<UUID> bye = Optional.empty();
        if (field.size() % 2 == 1) {
            UUID chosen = field.stream().min(Comparator.comparingInt(id -> byes.getOrDefault(id, 0))).orElseThrow();
            field.remove(chosen);
            byes.merge(chosen, 1, Integer::sum);
            bye = Optional.of(chosen);
        }
        var bouts = new ArrayList<Bout>();
        for (int i = 0; i < field.size(); i += 2) {
            var bout = new Bout(i / 2, field.get(i), field.get(i + 1));
            assignments.put(bout.left(), bout);
            assignments.put(bout.right(), bout);
            bouts.add(bout);
        }
        return new Draw(List.copyOf(bouts), bye);
    }

    Optional<UUID> lose(UUID loser) {
        contenders.remove(loser);
        var bout = assignments.remove(loser);
        if (bout == null) return Optional.empty();
        UUID winner = bout.opponent(loser);
        assignments.remove(winner);
        victories.merge(winner, 1, Integer::sum);
        return Optional.of(winner);
    }

    void hit(UUID attacker, UUID target, double amount) {
        if (opponents(attacker, target) && Double.isFinite(amount) && amount > 0)
            damage.merge(attacker, amount, Double::sum);
    }

    boolean opponents(UUID attacker, UUID target) {
        Bout bout = assignments.get(target);
        return bout != null && bout.opponent(target).equals(attacker);
    }

    UUID timeoutWinner(Bout bout, double leftHealth, double rightHealth) {
        int healthOrder = Double.compare(leftHealth, rightHealth);
        if (healthOrder != 0) return healthOrder > 0 ? bout.left() : bout.right();
        return damage.getOrDefault(bout.right(), 0d) > damage.getOrDefault(bout.left(), 0d) ? bout.right() : bout.left();
    }

    int remaining() { return contenders.size(); }
    boolean contains(UUID id) { return contenders.contains(id); }
    Set<UUID> survivors() { return Set.copyOf(contenders); }
    Bout assignment(UUID player) { return assignments.get(player); }
    Collection<Bout> liveBouts() { return Set.copyOf(assignments.values()); }
    boolean roundComplete() { return assignments.isEmpty(); }
    int victories(UUID player) { return victories.getOrDefault(player, 0); }
    int round() { return round; }
}
