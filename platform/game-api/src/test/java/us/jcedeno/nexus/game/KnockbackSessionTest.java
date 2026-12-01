package us.jcedeno.nexus.game;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.phase.WaitingPhase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class KnockbackSessionTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private MatchDriver match;
    private FakeNexusApi core;

    @Test void acceptedKnockbackParticipatesInTheKillFeedAndReportWithoutDamage() {
        start();
        var attacker = match.join("Attacker");
        var helper = match.join("Helper");
        var victim = match.join("Victim");
        var game = match.session();
        match.awaitPhase("fight", 30);
        game.recordKnockback(helper, victim);
        match.tick(1);
        game.recordKnockback(attacker, victim);
        var eliminated = game.participant(victim.getUniqueId()).orElseThrow();
        game.eliminate(eliminated, GameSession.EliminationCause.ENVIRONMENT);
        game.eliminate(eliminated, GameSession.EliminationCause.ENVIRONMENT);
        game.end(List.of(game.participant(attacker.getUniqueId()).orElseThrow()));

        var result = core.status().results().getFirst();
        assertThat(result.getStatsOrThrow(attacker.getUniqueId().toString()).getDeltasMap())
            .containsEntry("kills", 1L).doesNotContainKey("damage_dealt");
        assertThat(result.getStatsOrThrow(helper.getUniqueId().toString()).getDeltasMap()).containsEntry("assists", 1L);
        assertThat(result.getStatsOrThrow(victim.getUniqueId().toString()).getDeltasMap()).containsEntry("deaths", 1L);
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(1)));
    }

    @Test void expiredKnockbackCannotEarnKillCredit() {
        start();
        var attacker = match.join("Attacker");
        var victim = match.join("Victim");
        var game = match.session();
        match.awaitPhase("fight", 30);
        game.recordKnockback(attacker, victim);
        match.tick(21);
        game.eliminate(game.participant(victim.getUniqueId()).orElseThrow(), GameSession.EliminationCause.ENVIRONMENT);
        assertThat(game.participant(attacker.getUniqueId()).orElseThrow().kills()).isZero();
    }

    private void start() {
        paper.server().addSimpleWorld("arena");
        paper.enable(plugin -> {
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("test", ServerKind.SERVER_KIND_MINIGAME,
                3, Optional.empty(), Map.of("game.countdown-seconds", "1", "game.kill-credit-seconds", "1",
                    "game.recycle-seconds", "1")), false);
            var game = GameBootstrap.start(plugin, new GameDefinition("test", "Test", 2, 3, List.of("solo")),
                session -> new WaitingPhase(session, () -> new Phase() {
                    @Override public String id() { return "fight"; }
                    @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
                }));
            match = new MatchDriver(paper.server(), game);
        });
    }
}
