package us.jcedeno.nexus.bots;

import java.util.HashMap;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.geysermc.mcprotocollib.protocol.data.game.scoreboard.ObjectiveAction;
import org.geysermc.mcprotocollib.protocol.data.game.scoreboard.ScoreboardPosition;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.scoreboard.*;

/** Reconstructs the displayed sidebar from objective, score and team packets in either arrival order. */
final class Sidebar {
    private final Journal journal;
    private final Map<String, String> titles = new HashMap<>();
    private final Map<String, Map<String, String>> objectives = new HashMap<>();
    private final Map<String, String> teams = new HashMap<>();
    private final Map<String, String> prefixes = new HashMap<>();
    private final Map<String, String> suffixes = new HashMap<>();
    private String displayed = "";

    Sidebar(Journal journal) { this.journal = journal; }

    void display(ClientboundSetDisplayObjectivePacket p) {
        if (p.getPosition() != ScoreboardPosition.SIDEBAR) return;
        displayed = p.getName();
        journal.add("sidebar", titles.getOrDefault(displayed, ""));
        objectives.getOrDefault(displayed, Map.of()).keySet().forEach(this::line);
    }

    void objective(ClientboundSetObjectivePacket p) {
        if (p.getAction() == ObjectiveAction.REMOVE) {
            titles.remove(p.getName());
            objectives.remove(p.getName());
            if (displayed.equals(p.getName())) displayed = "";
            return;
        }
        String title = plain(p.getDisplayName());
        titles.put(p.getName(), title);
        if (displayed.equals(p.getName())) journal.add("sidebar", title);
    }

    void score(ClientboundSetScorePacket p) {
        objectives.computeIfAbsent(p.getObjective(), key -> new HashMap<>()).put(p.getOwner(), plain(p.getDisplay()));
        if (displayed.equals(p.getObjective())) line(p.getOwner());
    }

    void reset(ClientboundResetScorePacket p) {
        objectives.forEach((name, scores) -> {
            if (p.getObjective() == null || p.getObjective().equals(name)) scores.remove(p.getOwner());
        });
    }

    void team(ClientboundSetPlayerTeamPacket p) {
        String name = p.getTeamName();
        switch (p.getAction()) {
            case REMOVE -> {
                teams.entrySet().removeIf(e -> name.equals(e.getValue()));
                prefixes.remove(name);
                suffixes.remove(name);
            }
            case CREATE, UPDATE -> {
                prefixes.put(name, plain(p.getPlayerPrefix()));
                suffixes.put(name, plain(p.getPlayerSuffix()));
            }
            default -> { }
        }
        if (p.getPlayers() != null) {
            for (String owner : p.getPlayers()) {
                if (p.getAction() == org.geysermc.mcprotocollib.protocol.data.game.scoreboard.TeamAction.REMOVE_PLAYER)
                    teams.remove(owner, name);
                else teams.put(owner, name);
            }
        }
        teams.forEach((owner, memberOf) -> { if (memberOf.equals(name)) line(owner); });
    }

    private void line(String owner) {
        var score = objectives.getOrDefault(displayed, Map.of()).get(owner);
        if (score == null) return;
        String team = teams.getOrDefault(owner, "");
        String text = score.isEmpty() ? prefixes.getOrDefault(team, "") + owner + suffixes.getOrDefault(team, "") : score;
        journal.add("sidebar", text.replaceAll("§[0-9a-fk-or]", ""));
    }

    private static String plain(Component text) {
        return text == null ? "" : PlainTextComponentSerializer.plainText().serialize(text);
    }
}
