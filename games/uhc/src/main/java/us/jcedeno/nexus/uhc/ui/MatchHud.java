package us.jcedeno.nexus.uhc.ui;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.RenderType;
import org.bukkit.scoreboard.Scoreboard;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.uhc.match.UhcMatch;

/** Combines the Nexus sidebar with tab health and team nametags on its scoreboard. */
public final class MatchHud implements AutoCloseable {
    private final UhcMatch match;
    private final Map<UUID, Component> displayNames = new HashMap<>();

    /** Starts periodic health and roster updates. */
    public MatchHud(UhcMatch match) {
        this.match = match;
        Bukkit.getScheduler().runTaskTimer(match.plugin(), this::update, 10, 20);
    }

    /** Adds the match sidebar to an admitted player or spectator. */
    public void show(Player player) {
        match.api().sidebars().show(player, viewer -> match.text().get(viewer, "hud.title"), this::lines, 20);
    }

    /** Removes all match sidebar and tab presentation for the viewer. */
    public void hide(Player player) {
        match.api().sidebars().hide(player);
        displayNames.remove(player.getUniqueId());
        player.playerListName(null);
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            Scoreboard board = viewer.getScoreboard();
            var tab = board.getObjective("uhc_tab_hp");
            var below = board.getObjective("uhc_name_hp");
            if (tab != null) tab.getScore(player.getName()).resetScore();
            if (below != null) below.getScore(player.getName()).resetScore();
        }
    }

    private List<Component> lines(Player player) {
        long sides = match.session().alive().stream()
                .map(p -> p.team().map(Team::id).orElse(p.uuid().toString())).distinct().count();
        int kills = match.session().participant(player.getUniqueId()).map(Participant::kills).orElse(0);
        int teamKills = match.session().teams().teamOf(player.getUniqueId()).stream().flatMap(team -> team.members().stream())
                .flatMap(id -> match.session().participant(id).stream()).mapToInt(Participant::kills).sum();
        var world = match.worlds() == null ? null : match.worlds().overworld();
        long border = world == null ? match.rules().number(BORDER_START) : Math.round(world.getWorldBorder().getSize());
        var text = match.text();
        List<Component> lines = new ArrayList<>();
        lines.add(text.get(player, "stage." + match.stage().id()));
        if (!match.stage().locked()) {
            lines.add(text.get(player, "hud.roster", "players", match.session().alive().size(),
                    "minimum", match.rules().number(MIN_PLAYERS)));
            lines.add(text.get(player, "hud.mode", "mode", match.rules().modeId()));
            lines.add(text.get(player, "hud.scenarios", "count", match.scenarios().enabledCount()));
            return List.copyOf(lines);
        }
        lines.add(text.get(player, "hud.timer", "time", UhcMatch.formatTime(match.elapsedSeconds())));
        match.nextMilestone().ifPresent(next -> lines.add(text.get(player, "hud.next",
                "milestone", text.get(player, UhcMatch.milestoneKey(next)),
                "time", UhcMatch.formatTime(Math.max(0, next.second() - match.elapsedSeconds())))));
        lines.add(text.get(player, "hud.alive", "players", match.session().alive().size(), "teams", sides));
        lines.add(text.get(player, "hud.kills", "kills", kills, "teamkills", teamKills));
        lines.add(text.get(player, "hud.border", "size", border));
        lines.add(text.get(player, "hud.pvp", "status", text.get(player, match.pvpEnabled() ? "value.enabled" : "value.disabled")));
        return List.copyOf(lines);
    }

    private void update() {
        var online = List.copyOf(Bukkit.getOnlinePlayers());
        Map<String, Team> assignments = new HashMap<>();
        for (Player player : online) {
            Team team = match.session().teams().teamOf(player.getUniqueId()).orElse(null);
            Component name = team == null || match.session().teams().teamSize() == 1
                    ? Component.text(player.getName()) : Component.text(player.getName(), team.color());
            if (!name.equals(displayNames.put(player.getUniqueId(), name))) player.playerListName(name);
            if (team != null && match.session().teams().teamSize() > 1) assignments.put(player.getName(), team);
        }
        for (Player viewer : online) {
            Scoreboard board = viewer.getScoreboard();
            if (board.getObjective("nexus") == null) continue;
            var tab = board.getObjective("uhc_tab_hp");
            if (tab == null) {
                tab = board.registerNewObjective("uhc_tab_hp", Criteria.DUMMY, Component.empty(), RenderType.HEARTS);
                tab.setDisplaySlot(DisplaySlot.PLAYER_LIST);
            }
            var below = board.getObjective("uhc_name_hp");
            if (below == null) {
                below = board.registerNewObjective("uhc_name_hp", Criteria.DUMMY,
                        match.text().get(viewer, "hud.heart"));
                below.setDisplaySlot(DisplaySlot.BELOW_NAME);
            }
            for (var team : board.getTeams()) {
                if (!team.getName().startsWith("uhc_")) continue;
                for (String entry : team.getEntries()) {
                    Team current = assignments.get(entry);
                    if (current == null || !team.getName().equals("uhc_" + current.id())) team.removeEntry(entry);
                }
                if (team.getEntries().isEmpty()) team.unregister();
            }
            for (Player player : online) {
                String entry = player.getName();
                Team team = assignments.get(entry);
                if (team != null) {
                    String key = "uhc_" + team.id();
                    var scoreboardTeam = board.getTeam(key);
                    if (scoreboardTeam == null) {
                        scoreboardTeam = board.registerNewTeam(key);
                        scoreboardTeam.color(team.color());
                    }
                    if (!scoreboardTeam.hasEntry(entry)) scoreboardTeam.addEntry(entry);
                }
                if (match.playing(player)) {
                    int health = (int) Math.ceil(player.getHealth() + player.getAbsorptionAmount());
                    if (!tab.getScore(entry).isScoreSet() || tab.getScore(entry).getScore() != health) tab.getScore(entry).setScore(health);
                    if (!below.getScore(entry).isScoreSet() || below.getScore(entry).getScore() != health) below.getScore(entry).setScore(health);
                } else {
                    tab.getScore(entry).resetScore();
                    below.getScore(entry).resetScore();
                }
            }
        }
    }

    @Override
    public void close() { Bukkit.getOnlinePlayers().forEach(this::hide); }
}
