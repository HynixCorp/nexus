package us.jcedeno.nexus.uhc.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.PaperExtension;
import us.jcedeno.nexus.uhc.combat.MatchRules;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;
import us.jcedeno.nexus.uhc.ui.UhcText;

class UhcResultTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void reportsClassicAliasesAndDispatchesEffectsUsingCreditedAttacker() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var winner = paper.server().addPlayer("Aster");
            var other = paper.server().addPlayer("Birch");
            var core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("uhc", ServerKind.SERVER_KIND_CUSTOM_GAME,
                2, Optional.empty(), Map.of()), false);
            var cosmetics = mock(CosmeticHooks.class);
            paper.server().getServicesManager().register(CosmeticHooks.class, cosmetics, plugin, ServicePriority.Normal);

            var rules = SettingsFixtures.rules(Map.of());
            var session = new UhcSession(plugin, core, rules, new GameDefinition("uhc", "UHC", 2, 2, List.of("solo")),
                winning -> {});
            var match = mock(UhcMatch.class);
            when(match.session()).thenReturn(session);
            when(match.text()).thenReturn(new UhcText(core.messages()));
            when(match.rules()).thenReturn(rules);
            when(match.started()).thenReturn(true);
            when(match.playing(winner)).thenReturn(true);
            var events = paper.server().getPluginManager();
            events.registerEvents(new MatchPlayers(match, null, null), plugin);
            events.registerEvents(new MatchRules(match), plugin);

            session.transition(phase("lobby", GameState.GAME_STATE_WAITING));
            var winningParticipant = session.join(winner);
            var losingParticipant = session.join(other);
            session.transition(phase("grace", GameState.GAME_STATE_IN_GAME));

            var shot = mock(Projectile.class);
            when(shot.getShooter()).thenReturn(winner);
            new ProjectileLaunchEvent(shot).callEvent();
            var location = other.getLocation();
            session.damage(other.getUniqueId(), winner.getUniqueId(), 20);
            session.eliminate(losingParticipant, EliminationCause.KILLED);
            session.end(List.of(winningParticipant));

            verify(cosmetics).projectile(winner, shot);
            verify(cosmetics).kill(winner, other, location, true);
            verify(cosmetics).death(other, location);
            verify(cosmetics).victory(List.of(winner), Duration.ofSeconds(rules.number(us.jcedeno.nexus.uhc.config.Rule.END_DELAY)));
            assertThat(core.status().results()).singleElement().satisfies(result -> {
                assertThat(result.getStatsOrThrow(winner.getUniqueId().toString()).getDeltasMap())
                    .containsEntry("wins", 1L).containsEntry("kills", 1L)
                    .containsEntry("games_played", 1L).containsEntry("matches_played", 1L);
                assertThat(result.getStatsOrThrow(other.getUniqueId().toString()).getDeltasMap())
                    .containsEntry("deaths", 1L).containsEntry("losses", 1L)
                    .containsEntry("games_played", 1L).containsEntry("matches_played", 1L);
            });
        });
    }

    private static Phase phase(String id, GameState state) {
        return new Phase() {
            @Override public String id() { return id; }
            @Override public GameState gameState() { return state; }
        };
    }
}
