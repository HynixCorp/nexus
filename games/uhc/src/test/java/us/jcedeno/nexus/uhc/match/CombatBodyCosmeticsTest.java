package us.jcedeno.nexus.uhc.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static us.jcedeno.nexus.proto.v1.GameState.GAME_STATE_IN_GAME;
import static us.jcedeno.nexus.proto.v1.GameState.GAME_STATE_WAITING;

import java.util.Map;
import java.util.Optional;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.PaperExtension;
import us.jcedeno.nexus.uhc.combat.PlayerSnapshot;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;

class CombatBodyCosmeticsTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void offlineBodyDeathEmitsBothHooksAtTheBodyAndCreditsTheOnlineAttackerOnce() {
        var world = paper.server().addSimpleWorld("uhc");
        var cosmetics = mock(CosmeticHooks.class);
        paper.enable(plugin -> {
            var api = FakeNexusApi.install(plugin, new FakeNexusApi.Context("uhc", ServerKind.SERVER_KIND_MINIGAME,
                8, Optional.empty(), Map.of()), true);
            paper.server().getServicesManager().register(CosmeticHooks.class, cosmetics, plugin, ServicePriority.Normal);
            var match = new UhcMatch(plugin, api, SettingsFixtures.rules(Map.of("uhc.golden-heads", "false")));
            var session = match.session();
            session.transition(phase("waiting", GAME_STATE_WAITING));
            var killer = paper.server().addPlayer("Attacker");
            var victim = paper.server().addPlayer("Victim");
            var attacker = session.join(killer);
            var entrant = session.join(victim);
            session.transition(phase("combat", GAME_STATE_IN_GAME));
            session.damage(entrant.uuid(), attacker.uuid(), 3);
            var at = new Location(world, 21, 74, 12);

            match.bodies().disconnect(entrant.uuid(), mock(PlayerSnapshot.class), 12, at, false, Component.empty());
            session.quit(victim, true);
            victim.disconnect();
            match.bodyDeath(entrant.uuid(), at);
            match.bodyDeath(entrant.uuid(), at);

            assertThat(entrant.state()).isEqualTo(Participant.State.ELIMINATED);
            assertThat(attacker.stat("kills")).isEqualTo(1);
            verify(cosmetics).death(entrant.uuid(), at);
            verify(cosmetics).kill(killer, entrant.uuid(), at, true);
            verifyNoMoreInteractions(cosmetics);
        });
    }

    private static Phase phase(String id, GameState state) {
        return new Phase() {
            @Override public String id() { return id; }

            @Override public GameState gameState() { return state; }
        };
    }
}
