package us.jcedeno.nexus.uhc.match;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.core.status.ServerStatus;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.game.event.GameStartEvent;
import us.jcedeno.nexus.game.event.PhaseChangeEvent;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static us.jcedeno.nexus.proto.v1.GameState.*;

class UhcSessionTest {
    private final Plugin plugin = mock(Plugin.class);
    private final NexusApi api = mock(NexusApi.class);
    private final ServerStatus status = mock(ServerStatus.class);
    private final PluginManager events = mock(PluginManager.class);
    private final BukkitScheduler scheduler = mock(BukkitScheduler.class);

    @Test void endingDuringExitSupersedesThePendingStart() {
        withSession(session -> {
            Phase lobby = phase("lobby", GAME_STATE_WAITING);
            Phase grace = phase("grace", GAME_STATE_IN_GAME);
            session.transition(lobby);
            doAnswer(call -> {
                session.end(List.of());
                return null;
            }).when(lobby).onExit();

            session.transition(grace);

            assertThat(session.state()).isEqualTo(GAME_STATE_ENDING);
            verify(lobby).onExit();
            verify(grace, never()).onEnter();
            verify(events, never()).callEvent(any(GameStartEvent.class));
        });
    }

    @Test void endingDuringEnterSuppressesStartAndAnyQueuedOrdinaryPhase() {
        withSession(session -> {
            Phase grace = phase("grace", GAME_STATE_IN_GAME);
            Phase pvp = phase("pvp", GAME_STATE_IN_GAME);
            doAnswer(call -> {
                session.transition(pvp);
                session.end(List.of());
                return null;
            }).when(grace).onEnter();

            session.transition(grace);

            assertThat(session.state()).isEqualTo(GAME_STATE_ENDING);
            verify(pvp, never()).onEnter();
            verify(events, never()).callEvent(any(GameStartEvent.class));
        });
    }

    @Test void endingFromPhaseChangePublishesOneStableResultWithoutAStartEvent() {
        withSession(session -> {
            doAnswer(call -> {
                Event event = call.getArgument(0);
                if (event instanceof PhaseChangeEvent change && change.current().gameState() == GAME_STATE_IN_GAME) {
                    session.end(List.of());
                }
                return null;
            }).when(events).callEvent(any(Event.class));

            session.transition(phase("grace", GAME_STATE_IN_GAME));
            session.end(List.of());

            var ended = org.mockito.ArgumentCaptor.forClass(GameEndEvent.class);
            verify(events).callEvent(ended.capture());
            verify(events, never()).callEvent(any(GameStartEvent.class));
            assertThat(UUID.fromString(ended.getValue().result().getResultId()).toString())
                    .isEqualTo(ended.getValue().result().getResultId());
            assertThat(session.state()).isEqualTo(GAME_STATE_ENDING);
        });
    }

    @Test void managedRecycleWaitsForTheResultAcknowledgment() {
        withSession(session -> {
            var acknowledgment = new CompletableFuture<Void>();
            var timeout = mock(BukkitTask.class);
            when(status.reportMatchResult(any())).thenReturn(acknowledgment);
            when(status.requestShutdown("UHC match ended", Duration.ZERO))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), eq(600L))).thenReturn(timeout);

            session.restore(savedMatch(2));
            session.transition(phase("grace", GAME_STATE_IN_GAME));
            session.end(List.of());
            session.recycle(Duration.ZERO);
            verify(status, never()).requestShutdown(anyString(), any());

            acknowledgment.complete(null);
            verify(timeout).cancel();
            verify(status).requestShutdown("UHC match ended", Duration.ZERO);
        });
    }

    @Test void soloMatchAndAbortedMultiplayerMatchFinishLocallyWithoutReportingStats() {
        for (int players : List.of(1, 2)) {
            withSession(session -> {
                session.restore(savedMatch(players));
                session.transition(phase("grace", GAME_STATE_IN_GAME));
                if (players == 1) session.end(session.alive());
                else session.abort();
                assertThat(session.state()).isEqualTo(GAME_STATE_ENDING);
                verify(status, never()).reportMatchResult(any());
            });
        }
    }

    private static UhcSession.Saved savedMatch(int count) {
        var entrants = java.util.stream.IntStream.range(0, count).mapToObj(i ->
                new UhcSession.SavedEntrant(UUID.randomUUID(), "Player" + i,
                        us.jcedeno.nexus.game.participant.Participant.State.ALIVE,
                        Map.of("kills", 1L), Map.of(), 0, 0, 0, 0)).toList();
        return new UhcSession.Saved(UUID.randomUUID(), 600, entrants);
    }

    private void withSession(Consumer<UhcSession> action) {
        when(plugin.getLogger()).thenReturn(Logger.getLogger("UhcSessionTest"));
        when(api.status()).thenReturn(status);
        var context = mock(ServerContext.class);
        when(context.intSetting("game.result-flush-seconds", 30)).thenReturn(30);
        when(api.context()).thenReturn(context);
        when(status.reportMatchResult(any())).thenReturn(CompletableFuture.completedFuture(null));
        var reference = new java.util.concurrent.atomic.AtomicReference<UhcSession>();
        var session = new UhcSession(plugin, api, SettingsFixtures.rules(Map.of()),
                new GameDefinition("uhc", "UHC", 2, 10, List.of("solo")),
                winners -> reference.get().transition(phase("ending", GAME_STATE_ENDING)));
        reference.set(session);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(events);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            action.accept(session);
        }
    }

    private static Phase phase(String id, GameState state) {
        var phase = mock(Phase.class);
        when(phase.id()).thenReturn(id);
        when(phase.gameState()).thenReturn(state);
        return phase;
    }
}
