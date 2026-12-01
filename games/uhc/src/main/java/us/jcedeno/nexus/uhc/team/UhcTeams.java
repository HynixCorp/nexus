package us.jcedeno.nexus.uhc.team;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.kyori.adventure.text.format.NamedTextColor;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.game.team.TeamService;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.config.UhcSettings.TeamMode;

/** TeamService supporting host-editable rosters and the two named Red vs Blue sides. */
public final class UhcTeams implements TeamService {
    private static final List<NamedTextColor> COLORS = List.of(NamedTextColor.RED, NamedTextColor.BLUE,
            NamedTextColor.GREEN, NamedTextColor.YELLOW, NamedTextColor.AQUA, NamedTextColor.LIGHT_PURPLE,
            NamedTextColor.GOLD, NamedTextColor.DARK_GREEN);
    private final Supplier<List<UUID>> entrants;
    private final Predicate<UUID> alive;
    private final Map<String, Roster> groups = new LinkedHashMap<>();
    private final Map<UUID, Roster> members = new HashMap<>();
    private UhcSettings rules;
    private boolean friendlyFire;
    private int serial;

    /** Begins with empty rosters using the supplied participant sources. */
    public UhcTeams(UhcSettings rules, Supplier<List<UUID>> entrants, Predicate<UUID> alive) {
        this.entrants = entrants;
        this.alive = alive;
        configure(rules);
    }

    /** Changes lobby formation rules and clears rosters if their structure changed. */
    public void configure(UhcSettings updated) {
        if (rules == null || rules.teamMode() != updated.teamMode() || rules.teamSize() != updated.teamSize()) {
            groups.clear();
            members.clear();
            serial = 0;
            if (updated.teamMode() == TeamMode.RED_VS_BLUE) {
                groups.put("red", new Roster("red", "Red", NamedTextColor.RED));
                groups.put("blue", new Roster("blue", "Blue", NamedTextColor.BLUE));
            }
        }
        rules = updated;
        friendlyFire = rules.enabled(Rule.FRIENDLY_FIRE);
    }

    /** Saves roster order, which also determines chosen team leadership. */
    public Saved snapshot() {
        return new Saved(serial, friendlyFire, groups.values().stream()
                .map(team -> new Group(team.id, team.name, team.color.toString(), List.copyOf(team.members))).toList());
    }

    /** Restores exact team IDs and membership before exposing the recovered roster. */
    public void restore(Saved snapshot) {
        serial = snapshot.serial();
        friendlyFire = snapshot.friendlyFire();
        groups.clear();
        members.clear();
        for (Group group : snapshot.groups()) {
            var team = new Roster(group.id(), group.name(), NamedTextColor.NAMES.value(group.color()));
            groups.put(group.id(), team);
            team.members.addAll(group.members());
            group.members().forEach(id -> members.put(id, team));
        }
    }

    public record Saved(int serial, boolean friendlyFire, List<Group> groups) {}
    public record Group(String id, String name, String color, List<UUID> members) {}

    @Override public int teamSize() { return rules.teamSize(); }
    @Override public Collection<Team> teams() { return List.copyOf(groups.values()); }
    @Override public Optional<Team> teamOf(UUID player) { return Optional.ofNullable(members.get(player)); }
    @Override public boolean friendlyFire() { return friendlyFire; }
    @Override public void friendlyFire(boolean enabled) { friendlyFire = enabled; }

    /** Whether this participant leads the supplied team. */
    public boolean leads(Team team, UUID player) {
        Roster roster = groups.get(team.id());
        return roster == team && !roster.members.isEmpty() && roster.members.getFirst().equals(player);
    }

    /** Transfers leadership within an existing chosen team without altering its membership. */
    public boolean transfer(UUID leader, UUID to) {
        Roster team = members.get(leader);
        if (team == null || !leads(team, leader) || members.get(to) != team) return false;
        team.members.addFirst(to);
        return true;
    }

    @Override
    public Team create(UUID leader) {
        Roster previous = members.get(leader);
        if (previous != null) {
            return previous;
        }
        Roster roster = rules.teamMode() == TeamMode.RED_VS_BLUE ? available().orElseThrow() : newTeam();
        join(roster, leader);
        return roster;
    }

    private Roster newTeam() {
        int number = ++serial;
        var roster = new Roster("t" + number, "Team " + number, COLORS.get((number - 1) % COLORS.size()));
        groups.put(roster.id(), roster);
        return roster;
    }

    @Override
    public boolean join(Team team, UUID player) {
        Roster roster = groups.get(team.id());
        if (roster != team) {
            return false;
        }
        if (roster == members.get(player)) {
            return true;
        }
        if (roster.members.size() >= teamSize()) {
            return false;
        }
        leave(player);
        roster.members.add(player);
        members.put(player, roster);
        return true;
    }

    @Override
    public void leave(UUID player) {
        Roster old = members.remove(player);
        if (old != null) {
            old.members.remove(player);
            if (old.members.isEmpty() && rules.teamMode() != TeamMode.RED_VS_BLUE) {
                groups.remove(old.id());
            }
        }
    }

    @Override
    public void autoAssign() {
        var players = new ArrayList<>(entrants.get());
        Collections.shuffle(players);
        if (rules.teamMode() == TeamMode.RANDOM) {
            int targetCount = Math.max(Math.min(2, players.size()), Math.ceilDiv(players.size(), teamSize()));
            while (groups.size() < targetCount) {
                newTeam();
            }
        }
        for (UUID player : players) {
            if (!members.containsKey(player)) {
                assign(player);
            }
        }
        if (rules.teamMode() == TeamMode.CHOSEN && players.size() >= 2 && groups.size() == 1) {
            Roster existing = groups.values().iterator().next();
            join(newTeam(), existing.members.getLast());
        }
        if (rules.teamMode() == TeamMode.RED_VS_BLUE && players.size() >= 2) {
            var red = groups.get("red");
            var blue = groups.get("blue");
            if (red.members.isEmpty()) join(red, blue.members.getLast());
            if (blue.members.isEmpty()) join(blue, red.members.getLast());
        }
    }

    /** Whether a first-time late entrant can still be assigned. */
    public boolean canAssign() { return rules.teamMode() != TeamMode.RED_VS_BLUE || available().isPresent(); }

    /** Assigns a late entrant to a team with available space. */
    public Team assign(UUID player) {
        Team existing = members.get(player);
        if (existing != null) {
            return existing;
        }
        Roster chosen = available().orElseGet(() -> {
            if (rules.teamMode() == TeamMode.RED_VS_BLUE) {
                throw new IllegalStateException("Both sides are full");
            }
            return newTeam();
        });
        join(chosen, player);
        return chosen;
    }

    private Optional<Roster> available() {
        return groups.values().stream().filter(group -> group.members.size() < teamSize())
                .filter(group -> rules.teamMode() == TeamMode.RED_VS_BLUE || group.members.isEmpty() || group.alive())
                .min(Comparator.comparingInt(group -> group.members.size()));
    }

    private final class Roster implements Team {
        private final String id;
        private final String name;
        private final NamedTextColor color;
        private final LinkedHashSet<UUID> members = new LinkedHashSet<>();

        private Roster(String id, String name, NamedTextColor color) {
            this.id = id;
            this.name = name;
            this.color = color;
        }

        public String id() { return id; }
        public String name() { return name; }
        public NamedTextColor color() { return color; }
        public Set<UUID> members() { return Set.copyOf(members); }
        public boolean alive() { return members.stream().anyMatch(alive); }
    }
}
