package us.jcedeno.nexus.buildbattle;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;

/** A review accepts a single locked rating from each eligible visitor. */
final class Ratings {
    enum Grade {
        ROUGH("rough", Material.RED_TERRACOTTA),
        PROMISING("promising", Material.ORANGE_TERRACOTTA),
        SOLID("solid", Material.YELLOW_TERRACOTTA),
        POLISHED("polished", Material.LIME_TERRACOTTA),
        REMARKABLE("remarkable", Material.CYAN_TERRACOTTA),
        SHOWPIECE("showpiece", Material.AMETHYST_SHARD);

        final String id;
        final Material icon;

        Grade(String id, Material icon) {
            this.id = id;
            this.icon = icon;
        }

        int points() { return ordinal() + 1; }
    }

    record Score(int points, int votes, int drawOrder) implements Comparable<Score> {
        @Override
        public int compareTo(Score other) {
            int average = Long.compare((long) other.points * Math.max(1, votes),
                (long) points * Math.max(1, other.votes));
            if (average != 0) return average;
            int participation = Integer.compare(other.votes, votes);
            return participation != 0 ? participation : Integer.compare(drawOrder, other.drawOrder);
        }
    }

    private final Set<UUID> owners;
    private final Map<UUID, Grade> locked = new HashMap<>();

    Ratings(Collection<UUID> owners) { this.owners = Set.copyOf(owners); }

    boolean locked(UUID voter) { return locked.containsKey(voter); }
    boolean owns(UUID voter) { return owners.contains(voter); }

    boolean vote(UUID voter, Grade grade) {
        return !owns(voter) && locked.putIfAbsent(voter, grade) == null;
    }

    Score score(int drawOrder) {
        return new Score(locked.values().stream().mapToInt(Grade::points).sum(), locked.size(), drawOrder);
    }

    static List<Grade> grades() { return List.of(Grade.values()); }
}
