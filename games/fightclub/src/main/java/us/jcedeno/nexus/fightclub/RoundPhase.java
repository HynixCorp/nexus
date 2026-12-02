package us.jcedeno.nexus.fightclub;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.tournament.KnockoutTournament;
import us.jcedeno.nexus.proto.v1.GameState;
import static us.jcedeno.nexus.fightclub.ClubMatch.tag;

/** Drives all pits on one clock. Between draws every survivor has time at an anvil. */
final class RoundPhase implements Phase {
    private enum Stage { PREPARATION, FIGHT, SUDDEN_DEATH }
    private final ClubMatch match;
    // Resolve after the framework's MONITOR damage accounting and before the next clock decision.
    private final Map<KnockoutTournament.Bout, UUID> firstHits = new HashMap<>();
    private Stage stage;
    private List<Participant> entrants;
    private long deadline;

    RoundPhase(ClubMatch match) { this.match = match; }
    public String id() { return "tournament"; }
    public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }

    public void onEnter() {
        entrants = match.entrants();
        match.bracket = new KnockoutTournament(entrants.stream().map(Participant::uuid).toList(), new Random());
        for (var p : match.session.alive()) {
            if (p.state() == Participant.State.DISCONNECTED) disqualify(p.uuid());
        }
        for (var p : entrants) p.player().ifPresent(player -> {
            ClubMatch.resetFighter(player);
            match.equipment.start(player);
        });
        if (entrants.size() >= 2) draw(0);
    }

    public void onTick(long ticks) {
        settleFirstHits();
        var game = match.bracket;
        if (game.remaining() <= 1) {
            var winners = game.survivors().stream().flatMap(id -> match.session.participant(id).stream()).toList();
            if (!winners.isEmpty()) match.broadcastTitle("champion", Sound.UI_TOAST_CHALLENGE_COMPLETE, tag("player", winners.getFirst().name()));
            finish(winners);
            return;
        }
        if (stage != Stage.PREPARATION && game.roundComplete()) {
            stage = Stage.PREPARATION;
            deadline = ticks + 20L * match.preparation;
            match.broadcastTitle("prepare", Sound.BLOCK_ANVIL_USE);
        }
        if (ticks >= deadline) {
            switch (stage) {
                case PREPARATION -> draw(ticks);
                case FIGHT -> suddenDeath(ticks);
                case SUDDEN_DEATH -> decide();
            }
        }
        if (ticks % 20 == 0) updateClock(ticks);
    }

    private void finish(List<Participant> winners) {
        var winningIds = winners.stream().map(Participant::uuid).collect(java.util.stream.Collectors.toSet());
        for (var participant : entrants) {
            match.session.stat(participant.uuid(), "games_played", 1);
            if (!winningIds.isEmpty() && !winningIds.contains(participant.uuid())) {
                match.session.stat(participant.uuid(), "losses", 1);
            }
        }
        match.session.end(winners);
    }

    private void draw(long ticks) {
        var draw = match.bracket.draw();
        stage = Stage.FIGHT;
        deadline = ticks + 20L * match.duel;
        match.broadcastTitle("round", Sound.BLOCK_BELL_USE, tag("round", match.bracket.round()));
        for (var bout : draw.bouts()) {
            enter(bout.left(), bout, true);
            enter(bout.right(), bout, false);
        }
        draw.bye().ifPresent(id -> {
            var player = Bukkit.getPlayer(id);
            if (player != null) match.equipment.reward(player, match.bracket.round());
            match.broadcast("bye", tag("player", match.name(id)));
        });
        updateClock(ticks);
    }

    private void enter(UUID id, KnockoutTournament.Bout bout, boolean left) {
        var p = Bukkit.getPlayer(id);
        if (p == null) {
            disqualify(id);
            return;
        }
        p.closeInventory();
        ClubMatch.resetFighter(p);
        match.equipment.equipRound(p, match.bracket.round());
        if (match.bracket.remaining() == 2) match.equipment.equipFinalist(p);
        p.teleport(match.rings.corner(bout.ring(), left));
        p.sendMessage(match.text(p, "opponent", tag("player", match.name(bout.opponent(id)))));
    }

    private void suddenDeath(long ticks) {
        stage = Stage.SUDDEN_DEATH;
        deadline = ticks + 20L * match.sudden;
        match.broadcastTitle("sudden", Sound.ENTITY_ENDER_DRAGON_GROWL);
        updateClock(ticks);
    }

    void recordHit(UUID attacker, UUID target, double damage) {
        match.bracket.hit(attacker, target, damage);
        if (sudden() && damage > 0 && match.bracket.opponents(attacker, target))
            firstHits.putIfAbsent(match.bracket.assignment(target), target);
    }

    boolean decided(KnockoutTournament.Bout bout) { return firstHits.containsKey(bout); }

    void settleFirstHits() {
        for (UUID target : List.copyOf(firstHits.values())) {
            if (match.bracket.assignment(target) != null)
                match.session.participant(target).ifPresent(p -> match.session.eliminate(p, EliminationCause.KILLED));
        }
        firstHits.clear();
    }

    private void decide() {
        for (var bout : match.bracket.liveBouts()) {
            var left = Bukkit.getPlayer(bout.left());
            var right = Bukkit.getPlayer(bout.right());
            if (left == null || right == null) {
                if (left == null) disqualify(bout.left());
                if (right == null) disqualify(bout.right());
                continue;
            }
            UUID winner = match.bracket.timeoutWinner(bout, left.getHealth(), right.getHealth());
            match.broadcast("decision", tag("player", match.name(winner)));
            disqualify(bout.opponent(winner));
        }
    }

    void disqualify(UUID id) {
        match.session.participant(id).ifPresent(p -> match.session.eliminate(p, EliminationCause.DISQUALIFIED));
    }

    void lost(UUID id) {
        var bout = match.bracket.assignment(id);
        match.bracket.lose(id).ifPresent(winner -> {
            match.session.stat(winner, "rounds_won", 1);
            match.broadcast("advance", tag("player", match.name(winner)), tag("wins", match.bracket.victories(winner)));
            var p = Bukkit.getPlayer(winner);
            if (p != null) {
                p.teleport(match.rings.stand(bout.ring()));
                if (match.bracket.remaining() > 1) match.equipment.reward(p, match.bracket.round());
            }
        });
    }

    boolean sudden() { return stage == Stage.SUDDEN_DEATH; }

    private void updateClock(long ticks) {
        int left = (int) Math.max(0, Math.ceilDiv(deadline - ticks, 20));
        switch (stage) {
            case PREPARATION -> match.clock("prep-clock", left, match.preparation, BossBar.Color.BLUE);
            case FIGHT -> match.clock("fight-clock", left, match.duel, BossBar.Color.GREEN);
            case SUDDEN_DEATH -> match.clock("sudden-clock", left, match.sudden, BossBar.Color.RED);
        }
    }

    public void onExit() { match.hideBars(); }
}
