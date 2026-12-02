package us.jcedeno.nexus.uhc.ui;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.RenderType;
import org.bukkit.scoreboard.Scoreboard;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.uhc.match.UhcMatch;

/** Shares one roster sample across viewers and applies only changed tab and nametag entries. */
public final class MatchHud implements AutoCloseable {
    private final UhcMatch match;
    private final Set<Scoreboard> initialized = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<java.util.Locale, Map<String, Component>> rendered = new HashMap<>();
    private us.jcedeno.nexus.uhc.match.UhcStage renderedStage;
    private long renderedSecond = -1;
    private Map<String, Subject> subjects = Map.of();
    private Facts facts = new Facts(0, 0, Map.of());

    /** Starts periodic health and roster sampling. */
    public MatchHud(UhcMatch match) {
        this.match = match;
        Bukkit.getScheduler().runTaskTimer(match.plugin(), this::update, 10, 20);
    }

    /** Adds the match sidebar to an admitted player or spectator. */
    public void show(Player player) {
        match.api().sidebars().show(player, viewer -> match.text().get(viewer, "hud.title"), this::lines, 20);
    }

    /** Removes the viewer's sidebar and display name; other views reconcile on the next update. */
    public void hide(Player player) {
        match.api().sidebars().hide(player);
        player.playerListName(null);
    }

    private List<Component> lines(Player player) {
        var text = match.text();
        long second = match.elapsedSeconds();
        if (match.stage() != renderedStage || second != renderedSecond) {
            rendered.clear();
            renderedStage = match.stage();
            renderedSecond = second;
        }
        // Most lines are identical for every viewer of a locale, so 100 sidebars parse each of them once a second.
        var cache = rendered.computeIfAbsent(match.api().messages().locale(player), ignored -> new HashMap<>());
        List<Component> lines = new ArrayList<>(7);
        lines.add(cache.computeIfAbsent("stage", ignored -> text.get(player, "stage." + match.stage().id())));
        if (!match.stage().locked()) {
            lines.add(cache.computeIfAbsent("roster", ignored -> text.get(player, "hud.roster",
                    "players", facts.alive(), "minimum", match.rules().number(MIN_PLAYERS))));
            lines.add(cache.computeIfAbsent("mode", ignored -> text.get(player, "hud.mode", "mode", match.rules().modeId())));
            lines.add(cache.computeIfAbsent("scenarios", ignored -> text.get(player, "hud.scenarios",
                    "count", match.scenarios().enabledCount())));
            return lines;
        }
        int kills = match.session().participant(player.getUniqueId()).map(Participant::kills).orElse(0);
        int teamKills = match.session().teams().teamOf(player.getUniqueId())
                .map(team -> facts.teamKills().getOrDefault(team.id(), 0)).orElse(kills);
        lines.add(cache.computeIfAbsent("timer", ignored -> text.get(player, "hud.timer", "time", UhcMatch.formatTime(second))));
        match.nextMilestone().ifPresent(next -> lines.add(cache.computeIfAbsent("next", ignored -> text.get(player, "hud.next",
                "milestone", text.get(player, UhcMatch.milestoneKey(next)),
                "time", UhcMatch.formatTime(Math.max(0, next.second() - second))))));
        lines.add(cache.computeIfAbsent("alive", ignored -> text.get(player, "hud.alive",
                "players", facts.alive(), "teams", facts.sides())));
        lines.add(cache.computeIfAbsent(kills == 0 && teamKills == 0 ? "kills" : "kills:" + kills + ":" + teamKills,
                ignored -> text.get(player, "hud.kills", "kills", kills, "teamkills", teamKills)));
        lines.add(cache.computeIfAbsent("border", ignored -> {
            var world = match.worlds() == null ? null : match.worlds().overworld();
            long border = world == null ? match.rules().number(BORDER_START) : Math.round(world.getWorldBorder().getSize());
            return text.get(player, "hud.border", "size", border);
        }));
        lines.add(cache.computeIfAbsent("pvp", ignored -> text.get(player, "hud.pvp",
                "status", text.get(player, match.pvpEnabled() ? "value.enabled" : "value.disabled"))));
        return lines;
    }

    private void sampleRoster() {
        var sides = new HashSet<String>();
        var kills = new HashMap<String, Integer>();
        int alive = 0;
        for (Participant participant : match.session().participants()) {
            if (participant.state() == Participant.State.ALIVE || participant.state() == Participant.State.DISCONNECTED) {
                alive++;
                // Public sides only: counting hidden factions would reveal how many moles survive.
                sides.add(us.jcedeno.nexus.uhc.match.WinnerDecider.side(participant));
            }
            if (participant.kills() > 0) {
                participant.team().ifPresent(team -> kills.merge(team.id(), participant.kills(), Integer::sum));
            }
        }
        facts = new Facts(alive, sides.size(), kills);
    }

    private void update() {
        long start = System.nanoTime();
        sampleRoster();
        rendered.clear();
        var online = Bukkit.getOnlinePlayers();
        var current = new HashMap<String, Subject>();
        var changed = new ArrayList<String>();
        boolean teams = match.session().teams().teamSize() > 1;
        for (Player player : online) {
            String entry = player.getName();
            Team team = teams ? match.session().teams().teamOf(player.getUniqueId()).orElse(null) : null;
            int hp = match.playing(player) ? (int) Math.ceil(player.getHealth() + player.getAbsorptionAmount()) : -1;
            var subject = new Subject(team == null ? null : "uhc_" + team.id(), team == null ? null : team.color(), hp);
            Subject previous = subjects.get(entry);
            if (!subject.equals(previous)) changed.add(entry);
            if (previous == null || !java.util.Objects.equals(subject.color(), previous.color()) || player.playerListName() == null) {
                player.playerListName(Component.text(entry).color(subject.color()));
            }
            current.put(entry, subject);
        }
        for (String old : subjects.keySet()) if (!current.containsKey(old)) changed.add(old);
        var activeBoards = Collections.newSetFromMap(new IdentityHashMap<Scoreboard, Boolean>());
        for (Player viewer : online) {
            Scoreboard board = viewer.getScoreboard();
            if (board.getObjective("nexus") == null || !activeBoards.add(board)) continue;
            var tab = board.getObjective("uhc_tab_hp");
            var below = board.getObjective("uhc_name_hp");
            boolean fresh = !initialized.contains(board) || tab == null || below == null;
            if (tab == null) {
                tab = board.registerNewObjective("uhc_tab_hp", Criteria.DUMMY, Component.empty(), RenderType.HEARTS);
                tab.setDisplaySlot(DisplaySlot.PLAYER_LIST);
            }
            if (below == null) {
                below = board.registerNewObjective("uhc_name_hp", Criteria.DUMMY, match.text().get(viewer, "hud.heart"));
                below.setDisplaySlot(DisplaySlot.BELOW_NAME);
            }
            if (fresh) {
                board.getTeams().stream().filter(team -> team.getName().startsWith("uhc_"))
                        .forEach(org.bukkit.scoreboard.Team::unregister);
                for (String old : subjects.keySet()) apply(board, tab, below, old, null, null);
                for (var entry : current.entrySet()) apply(board, tab, below, entry.getKey(), null, entry.getValue());
            } else {
                for (String entry : changed) apply(board, tab, below, entry, subjects.get(entry), current.get(entry));
            }
        }
        initialized.retainAll(activeBoards);
        initialized.addAll(activeBoards);
        subjects = current;
        match.hudTiming(System.nanoTime() - start);
    }

    private static void apply(Scoreboard board, Objective tab, Objective below, String name, Subject old, Subject subject) {
        if (old != null && old.team() != null && (subject == null || !old.team().equals(subject.team()))) {
            var team = board.getTeam(old.team());
            if (team != null) {
                team.removeEntry(name);
                if (team.getSize() == 0) team.unregister();
            }
        }
        if (subject != null && subject.team() != null && (old == null || !subject.team().equals(old.team()))) {
            var team = board.getTeam(subject.team());
            if (team == null) {
                team = board.registerNewTeam(subject.team());
                team.color(subject.color());
            }
            team.addEntry(name);
        }
        if (subject == null || subject.health() < 0) {
            tab.getScore(name).resetScore();
            below.getScore(name).resetScore();
        } else if (old == null || subject.health() != old.health()) {
            tab.getScore(name).setScore(subject.health());
            below.getScore(name).setScore(subject.health());
        }
    }

    @Override
    public void close() {
        Bukkit.getOnlinePlayers().forEach(this::hide);
        initialized.clear();
        subjects = Map.of();
    }

    private record Subject(String team, NamedTextColor color, int health) {}
    private record Facts(int alive, int sides, Map<String, Integer> teamKills) {}
}
