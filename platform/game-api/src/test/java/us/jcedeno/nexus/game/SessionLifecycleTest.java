package us.jcedeno.nexus.game;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.event.*;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class SessionLifecycleTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final List<String> events = new ArrayList<>();
    private GameSession game;
    private FakeNexusApi core;
    private MatchDriver match;

    @BeforeEach void start() {
        paper.server().addSimpleWorld("arena");
        paper.enable(plugin -> {
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("test", ServerKind.SERVER_KIND_MINIGAME,
                2, Optional.empty(), Map.of()), false);
            game = GameBootstrap.start(plugin, new GameDefinition("test", "Test", 1, 2, List.of("solo")),
                session -> phase("lobby", GameState.GAME_STATE_WAITING));
            match = new MatchDriver(paper.server(), game);
        });
        listen(new Listener() {
            @EventHandler public void phase(PhaseChangeEvent event) { events.add("change " + event.current().id()); }
            @EventHandler public void start(GameStartEvent event) { events.add("start"); }
            @EventHandler public void end(GameEndEvent event) { events.add("end"); }
        });
        events.clear();
    }

    private void listen(Listener listener) {
        paper.server().getPluginManager().registerEvents(listener, game.plugin());
    }

    private Phase phase(String id, GameState state) {
        return new Phase() {
            public String id() { return id; }
            public GameState gameState() { return state; }
            public void onEnter() { events.add("enter " + id); }
            public void onExit() { events.add("exit " + id); }
        };
    }

    @Test void endInPhaseChangeSupersedesQueuedTransitionsAndPendingStartAndEnter() {
        listen(new Listener() {
            @EventHandler public void change(PhaseChangeEvent event) {
                if (event.current().id().equals("fight")) {
                    game.transition(phase("queued", GameState.GAME_STATE_IN_GAME));
                    game.end(List.of());
                }
            }
        });
        game.transition(phase("fight", GameState.GAME_STATE_IN_GAME));
        assertThat(events).containsExactly("exit lobby", "change fight", "end", "change ending");
    }

    @Test void endDuringExitSkipsTheNextDestinationEntirely() {
        game.transition(new Phase() {
            public String id() { return "countdown"; }
            public GameState gameState() { return GameState.GAME_STATE_STARTING; }
            public void onExit() { game.end(List.of()); }
        });
        events.clear();
        game.transition(phase("fight", GameState.GAME_STATE_IN_GAME));
        assertThat(events).containsExactly("end", "change ending");
    }

    @Test void endInStartSupersedesPendingEnter() {
        listen(new Listener() {
            @EventHandler public void start(GameStartEvent event) { game.end(List.of()); }
        });
        game.transition(phase("fight", GameState.GAME_STATE_IN_GAME));
        assertThat(events).containsExactly("exit lobby", "change fight", "start", "end", "change ending");
    }

    @Test void endDuringSpectatorConversionSupersedesPendingEliminationEvent() {
        var player = match.join("Avery");
        var entrant = game.participant(player.getUniqueId()).orElseThrow();
        game.transition(phase("fight", GameState.GAME_STATE_IN_GAME));
        listen(new Listener() {
            @EventHandler public void mode(PlayerGameModeChangeEvent event) { game.end(List.of()); }
            @EventHandler public void eliminated(ParticipantEliminatedEvent event) { events.add("eliminated"); }
        });
        game.eliminate(entrant, GameSession.EliminationCause.FORFEIT);
        assertThat(events).endsWith("end", "exit fight", "change ending").doesNotContain("eliminated");
        assertThat(core.status().results()).singleElement().satisfies(result ->
            assertThat(result.getStatsOrThrow(entrant.uuid().toString()).getDeltasMap()).containsEntry("deaths", 1L));
    }

    @Test void eliminationAndEndListenersCannotCountTwiceOrRequestTwoRecycles() {
        var player = match.join("Avery");
        var entrant = game.participant(player.getUniqueId()).orElseThrow();
        game.transition(phase("fight", GameState.GAME_STATE_IN_GAME));
        listen(new Listener() {
            @EventHandler public void eliminated(ParticipantEliminatedEvent event) {
                events.add("eliminated");
                game.eliminate(entrant, event.cause());
                game.end(List.of());
            }
            @EventHandler public void end(GameEndEvent event) {
                game.eliminate(entrant, GameSession.EliminationCause.FORFEIT);
                game.end(List.of(entrant));
                game.recycle(Duration.ZERO);
            }
        });
        game.eliminate(entrant, GameSession.EliminationCause.FORFEIT);
        assertThat(events).containsExactly("exit lobby", "change fight", "start", "enter fight", "eliminated",
            "end", "exit fight", "change ending");
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersList()).isEmpty();
            assertThat(result.getStatsOrThrow(entrant.uuid().toString()).getDeltasMap()).containsOnlyKeys("deaths")
                .containsEntry("deaths", 1L);
        });
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ZERO));
    }
}
