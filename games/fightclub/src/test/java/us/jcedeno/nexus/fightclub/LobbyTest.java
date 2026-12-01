package us.jcedeno.nexus.fightclub;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.world.DuelRings;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Exercises the actual phase gate without generating a world or starting a server. */
class LobbyTest {
    private final GameSession session = mock(GameSession.class);
    private final NexusApi core = mock(NexusApi.class, RETURNS_DEEP_STUBS);
    private final DuelRings rings = mock(DuelRings.class);

    private ClubMatch lobby(ServerKind kind) {
        when(session.definition()).thenReturn(new GameDefinition("fightclub", "FightClub", 2, 24, List.of("solo")));
        when(core.context().kind()).thenReturn(kind);
        when(rings.ready()).thenReturn(true);
        var player = mock(Player.class);
        var first = mock(Participant.class);
        var second = mock(Participant.class);
        for (var participant : List.of(first, second)) {
            when(participant.state()).thenReturn(Participant.State.ALIVE);
            when(participant.player()).thenReturn(Optional.of(player));
        }
        when(session.alive()).thenReturn(List.of(first, second));
        return new ClubMatch(session, core, rings, mock(Equipment.class), new GameSettings(Map.of(), new YamlConfiguration()));
    }

    private void expectPhase(GameState expected) {
        var next = ArgumentCaptor.forClass(Phase.class);
        verify(session).transition(next.capture());
        assertThat(next.getValue().gameState()).isEqualTo(expected);
    }

    @Test void officialLobbyStartsWhenReadyAndCancelsIfTheRosterDrops() {
        var match = lobby(ServerKind.SERVER_KIND_MINIGAME);
        when(rings.ready()).thenReturn(false);
        match.lobby(false).onTick(1);
        verify(session, never()).transition(any());
        when(rings.ready()).thenReturn(true);
        match.lobby(false).onTick(2);
        expectPhase(GameState.GAME_STATE_STARTING);
        clearInvocations(session);
        when(session.alive()).thenReturn(List.of());
        match.lobby(true).onTick(300);
        expectPhase(GameState.GAME_STATE_WAITING);
    }

    @Test void customLobbyRequiresHostStart() {
        var match = lobby(ServerKind.SERVER_KIND_CUSTOM_GAME);
        match.lobby(false).onTick(600);
        verify(session, never()).transition(any());
        when(session.state()).thenReturn(GameState.GAME_STATE_WAITING);
        match.host(mock(Player.class), true);
        expectPhase(GameState.GAME_STATE_STARTING);
    }

    @Test void drainPreventsMatchStart() {
        var match = lobby(ServerKind.SERVER_KIND_MINIGAME);
        when(core.status().drainRequested()).thenReturn(true);
        match.lobby(false).onTick(1200);
        verify(session, never()).transition(any());
    }
}
