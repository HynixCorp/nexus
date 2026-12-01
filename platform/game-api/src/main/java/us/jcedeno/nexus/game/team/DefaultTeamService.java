package us.jcedeno.nexus.game.team;

import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.kyori.adventure.text.format.NamedTextColor;

/** Maintains disjoint rosters and fills the smallest available team first. */
public final class DefaultTeamService implements TeamService {
    private static final List<NamedTextColor> COLORS = List.of(NamedTextColor.RED, NamedTextColor.BLUE,
        NamedTextColor.GREEN, NamedTextColor.YELLOW, NamedTextColor.AQUA, NamedTextColor.LIGHT_PURPLE,
        NamedTextColor.GOLD, NamedTextColor.DARK_GREEN);
    private final int size;
    private final Supplier<List<UUID>> entrants;
    private final Predicate<UUID> alive;
    private final Map<String, Group> groups = new LinkedHashMap<>();
    private final Map<UUID, Group> members = new HashMap<>();
    private int serial;
    private boolean friendlyFire;

    public DefaultTeamService(String mode, Supplier<List<UUID>> entrants, Predicate<UUID> alive) {
        size = sizeFor(mode);
        this.entrants = entrants;
        this.alive = alive;
    }

    public static int sizeFor(String mode) {
        mode = mode.toLowerCase(Locale.ROOT);
        return switch (mode) {
            case "duos", "doubles" -> 2;
            case "trios" -> 3;
            case "squads" -> 4;
            default -> {
                if (!mode.startsWith("teams-")) yield 1;
                int count = Integer.parseInt(mode.substring(6));
                if (count < 1) throw new IllegalArgumentException("team size must be positive");
                yield count;
            }
        };
    }

    public int teamSize() { return size; }
    public boolean friendlyFire() { return friendlyFire; }
    public void friendlyFire(boolean enabled) { friendlyFire = enabled; }
    public Collection<Team> teams() { return List.copyOf(groups.values()); }
    public Optional<Team> teamOf(UUID player) { return Optional.ofNullable(members.get(player)); }

    public Team create(UUID leader) {
        if (members.containsKey(leader)) return members.get(leader);
        Group group = newGroup();
        join(group, leader);
        return group;
    }

    private Group newGroup() {
        int index = serial++;
        Group group = new Group("t" + (index + 1), COLORS.get(index % COLORS.size()));
        groups.put(group.id(), group);
        return group;
    }

    public boolean join(Team team, UUID player) {
        Group group = groups.get(team.id());
        if (group != team) return false;
        if (group.roster.contains(player)) return true;
        if (group.roster.size() >= size) return false;
        leave(player);
        group.roster.add(player);
        members.put(player, group);
        return true;
    }

    public void leave(UUID player) {
        Group old = members.remove(player);
        if (old == null) return;
        old.roster.remove(player);
        if (old.roster.isEmpty()) groups.remove(old.id());
    }

    public void autoAssign() {
        List<UUID> players = new ArrayList<>(entrants.get());
        Collections.shuffle(players);
        int needed = Math.ceilDiv(players.size(), size);
        // Consolidate small premade groups as units. Friends stay together even when
        // their sizes make a perfectly full set of teams impossible.
        while (groups.size() > needed) {
            Group smallest = groups.values().stream().min(Comparator.comparingInt(g -> g.roster.size())).orElseThrow();
            Group partner = groups.values().stream().filter(g -> g != smallest && g.roster.size() + smallest.roster.size() <= size)
                .max(Comparator.comparingInt(g -> g.roster.size())).orElse(null);
            if (partner == null) break;
            for (UUID id : List.copyOf(smallest.roster)) join(partner, id);
        }
        while (groups.size() < needed) newGroup();
        for (UUID uuid : players) {
            if (members.containsKey(uuid)) continue;
            Group target = groups.values().stream().filter(g -> g.roster.size() < size)
                .min(Comparator.comparingInt(g -> g.roster.size())).orElseGet(this::newGroup);
            join(target, uuid);
        }
    }

    private final class Group implements Team {
        private final String id;
        private final NamedTextColor color;
        final Set<UUID> roster = new LinkedHashSet<>();
        Group(String id, NamedTextColor color) { this.id = id; this.color = color; }
        public String id() { return id; }
        public String name() { return "Team " + id.substring(1); }
        public NamedTextColor color() { return color; }
        public Set<UUID> members() { return Set.copyOf(roster); }
        public boolean alive() { return roster.stream().anyMatch(alive); }
    }
}
