package us.jcedeno.nexus.core.identity;

import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

final class NameTags {
    private final Map<Scoreboard, Map<UUID, Team>> owned = new IdentityHashMap<>();

    void update(Collection<? extends Player> online, BiFunction<Player, Audience, IdentityFormat.NameTag> compose) {
        // A shared scoreboard has one visual result for all its viewers.
        var boards = new IdentityHashMap<Scoreboard, BoardView>();
        for (Player viewer : online) {
            boards.compute(viewer.getScoreboard(), (board, previous) ->
                previous == null ? new BoardView(viewer, false) : new BoardView(previous.viewer(), true));
        }
        for (var entry : boards.entrySet()) {
            Scoreboard board = entry.getKey();
            BoardView view = entry.getValue();
            var teams = owned.computeIfAbsent(board, unused -> new HashMap<>());
            for (Player subject : online) {
                var id = subject.getUniqueId();
                var team = teams.get(id);
                boolean differentWorld = !view.shared() && !subject.getWorld().equals(view.viewer().getWorld());
                if (differentWorld) {
                    unregister(teams.remove(id));
                    continue;
                }
                var tag = compose.apply(subject, view.shared() ? Audience.empty() : view.viewer());
                if (tag.empty()) {
                    unregister(teams.remove(id));
                    continue;
                }
                Team current = board.getEntryTeam(subject.getName());
                if (current != null && !sameTeam(team, current)) {
                    unregister(teams.remove(id));
                    continue;
                }
                if (team == null || team.getScoreboard() == null || current == null) {
                    unregister(teams.remove(id));
                    String name = "nxi_" + id.toString().replace("-", "").substring(0, 12);
                    if (board.getTeam(name) != null) continue;
                    team = board.registerNewTeam(name);
                    team.addEntry(subject.getName());
                    teams.put(id, team);
                }
                if (!team.prefix().equals(tag.prefix())) team.prefix(tag.prefix());
                if (!team.suffix().equals(tag.suffix())) team.suffix(tag.suffix());
                var color = tag.color() == null ? null : NamedTextColor.nearestTo(tag.color());
                var currentColor = team.hasColor() ? team.color() : null;
                if (!java.util.Objects.equals(color, currentColor)) team.color(color);
            }
        }
        Iterator<Map.Entry<Scoreboard, Map<UUID, Team>>> stale = owned.entrySet().iterator();
        while (stale.hasNext()) {
            var entry = stale.next();
            if (boards.containsKey(entry.getKey())) continue;
            entry.getValue().values().forEach(NameTags::unregister);
            stale.remove();
        }
    }

    boolean owns(Scoreboard board, UUID player, Team team) {
        var teams = owned.get(board);
        return teams != null && sameTeam(teams.get(player), team);
    }

    private static boolean sameTeam(Team owned, Team current) {
        return owned != null && owned.getScoreboard() != null && owned.getName().equals(current.getName());
    }

    void forget(UUID player) {
        owned.values().forEach(teams -> unregister(teams.remove(player)));
    }

    void clear() {
        owned.values().forEach(teams -> teams.values().forEach(NameTags::unregister));
        owned.clear();
    }

    private static void unregister(Team team) {
        if (team != null && team.getScoreboard() != null) team.unregister();
    }

    private record BoardView(Player viewer, boolean shared) {}
}
