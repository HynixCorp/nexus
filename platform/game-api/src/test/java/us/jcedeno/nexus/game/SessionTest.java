package us.jcedeno.nexus.game;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.status.*;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionTest {
    private MockedStatic<Bukkit> bukkit;
    private DefaultGameSession game;
    private ServerStatus status;
    private JavaPlugin plugin;

    @BeforeEach void setUp() {
        bukkit = mockStatic(Bukkit.class);
        plugin = mock(JavaPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var services = mock(ServicesManager.class);
        var events = mock(PluginManager.class);
        var core = mock(NexusApi.class);
        var context = mock(ServerContext.class);
        status = mock(ServerStatus.class);
        bukkit.when(Bukkit::getServicesManager).thenReturn(services);
        bukkit.when(Bukkit::getPluginManager).thenReturn(events);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        when(server.getServicesManager()).thenReturn(services);
        when(services.load(NexusApi.class)).thenReturn(core);
        when(core.context()).thenReturn(context);
        when(core.status()).thenReturn(status);
        when(context.settings()).thenReturn(Map.of("game.disconnect-grace-seconds", "1"));
        when(status.reportMatchResult(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(status.requestShutdown(anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
        game = new DefaultGameSession(plugin, new GameDefinition("test", "Test", 1, 1, List.of("solo")));
        game.transition(phase(GameState.GAME_STATE_WAITING));
    }
    @AfterEach void tearDown() { bukkit.close(); }

    private static Phase phase(GameState state) {
        return new Phase() {
            public String id() { return state.name(); }
            public GameState gameState() { return state; }
        };
    }

    private static Player player(String name) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn(name);
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        return player;
    }

    private void quit(Player player) {
        var event = mock(PlayerQuitEvent.class);
        when(event.getPlayer()).thenReturn(player);
        game.onQuit(event);
    }

    @Test void capacityRejoinAndGraceExpiryUseTheSameRoster() {
        var player = player("Avery");
        var p = game.join(player);
        var watcher = player("Sam");
        assertThat(game.join(watcher).state()).isEqualTo(State.SPECTATING);
        verify(watcher).setGameMode(GameMode.SPECTATOR);
        verify(status).openSlots(0);
        game.transition(phase(GameState.GAME_STATE_IN_GAME));
        quit(player);
        assertThat(p.state()).isEqualTo(State.DISCONNECTED);
        for (int i = 0; i < 10; i++) game.tick();
        assertThat(game.join(player)).isSameAs(p);
        assertThat(p.state()).isEqualTo(State.ALIVE);
        quit(player);
        for (int i = 0; i < 10; i++) game.tick();
        assertThat(p.state()).isEqualTo(State.DISCONNECTED);
        for (int i = 0; i < 10; i++) game.tick();
        assertThat(p.state()).isEqualTo(State.ELIMINATED);
        assertThat(game.alive()).isEmpty();
    }

    @Test void projectileSourceAndPriorAssisterReceiveCreditForAnEnvironmentalElimination() {
        game = new DefaultGameSession(plugin, new GameDefinition("test", "Test", 2, 3, List.of("solo")));
        game.transition(phase(GameState.GAME_STATE_WAITING));
        var bow = player("Bow");
        var sword = player("Sword");
        var victim = player("Target");
        var archer = game.join(bow);
        var helper = game.join(sword);
        var target = game.join(victim);
        game.transition(phase(GameState.GAME_STATE_IN_GAME));
        hit(sword, victim, 1.5);
        hit(bow, victim, 2.75);
        hit(bow, victim, 0.5);
        game.eliminate(target, GameSession.EliminationCause.ENVIRONMENT);
        game.eliminate(target, GameSession.EliminationCause.KILLED);
        assertThat(archer.kills()).isOne();
        assertThat(archer.stat("damage_dealt")).isEqualTo(3);
        assertThat(helper.stat("assists")).isOne();
        assertThat(target.stat("deaths")).isOne();
    }

    private void hit(Player attacker, Player target, double damage) {
        var event = mock(org.bukkit.event.entity.EntityDamageByEntityEvent.class);
        var source = mock(org.bukkit.damage.DamageSource.class);
        when(event.getDamageSource()).thenReturn(source);
        when(source.getCausingEntity()).thenReturn(attacker);
        when(event.getEntity()).thenReturn(target);
        when(event.getFinalDamage()).thenReturn(damage);
        game.recordHit(event);
    }

    @Test void shutdownWaitsForResultRpcAndRunsAfterTransportFailure() {
        var report = new CompletableFuture<Void>();
        when(status.reportMatchResult(any())).thenReturn(report);
        var p = game.join(player("Avery"));
        game.transition(phase(GameState.GAME_STATE_IN_GAME));
        game.end(List.of(p));
        verify(status, never()).requestShutdown(anyString(), any());
        report.completeExceptionally(new IllegalStateException("transport unavailable"));
        verify(status).requestShutdown("match ended", Duration.ofSeconds(15));
    }

    @Test void endingReportsOneResultExcludingSpectatorsAndRequestsOneRecycle() {
        var entrant = game.join(player("Avery"));
        game.join(player("Sam"));
        game.transition(phase(GameState.GAME_STATE_IN_GAME));
        game.stat(entrant.uuid(), "rounds", 2);
        game.stat(entrant.uuid(), "rounds", 1);
        game.end(List.of(entrant));
        game.end(List.of());
        game.recycle(Duration.ZERO);
        var result = ArgumentCaptor.forClass(MatchResult.class);
        verify(status).reportMatchResult(result.capture());
        assertThat(game.state()).isEqualTo(GameState.GAME_STATE_ENDING);
        assertThat(result.getValue().getParticipantsList()).extracting(PlayerRef::getName).containsExactly("Avery");
        assertThat(result.getValue().getWinnersList()).extracting(PlayerRef::getName).containsExactly("Avery");
        assertThat(result.getValue().getStatsOrThrow(entrant.uuid().toString()).getDeltasMap())
            .containsEntry("wins", 1L).containsEntry("rounds", 3L);
        verify(status).requestShutdown("match ended", Duration.ofSeconds(15));
    }
}
