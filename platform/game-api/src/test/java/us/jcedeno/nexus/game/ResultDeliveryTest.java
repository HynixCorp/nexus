package us.jcedeno.nexus.game;

import com.google.protobuf.util.JsonFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.event.PhaseChangeEvent;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class ResultDeliveryTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private MatchDriver match;
    private FakeNexusApi.Status status;

    private void start(Map<String, String> settings) {
        paper.server().addSimpleWorld("arena");
        paper.enable(plugin -> {
            status = FakeNexusApi.install(plugin, new FakeNexusApi.Context("test", ServerKind.SERVER_KIND_MINIGAME,
                2, Optional.empty(), settings), false).status();
            var game = GameBootstrap.start(plugin, new GameDefinition("test", "Test", 1, 2, List.of("solo")),
                ignored -> phase(GameState.GAME_STATE_WAITING));
            match = new MatchDriver(paper.server(), game);
        });
        match.join("Avery");
    }

    private Phase phase(GameState state) {
        return new Phase() {
            public String id() { return state.name(); }
            public GameState gameState() { return state; }
        };
    }

    @Test void retriesWithBackoffAndReusesTheOriginalResultUntilAcknowledged() throws InterruptedException {
        start(Map.of());
        status.reportReply(CompletableFuture.failedFuture(new IllegalStateException("unavailable")));
        match.session().transition(phase(GameState.GAME_STATE_IN_GAME));
        match.session().end(List.of());
        var result = status.results().getFirst();
        assertThat(UUID.fromString(result.getResultId()).toString()).isEqualTo(result.getResultId());
        assertThat(result.hasFinishedAt()).isTrue();
        match.tick(19);
        assertThat(status.results()).containsExactly(result);
        match.tick(1);
        assertThat(status.results()).containsExactly(result, result);
        var reply = new CompletableFuture<Void>();
        status.reportReply(reply);
        match.tick(39);
        assertThat(status.results()).hasSize(2);
        match.tick(1);
        assertThat(status.results()).containsExactly(result, result, result);
        assertThat(status.shutdowns()).isEmpty();
        Thread.ofPlatform().start(() -> reply.complete(null)).join();
        match.tick(1);
        assertThat(status.shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
        match.tick(600);
        assertThat(status.results()).hasSize(3);
        assertThat(status.shutdowns()).hasSize(1);
    }

    @Test void hungReportReleasesShutdownAtDeadlineAndLogsRecoverableJson() throws Exception {
        start(Map.of("game.result-flush-seconds", "2", "game.recycle-seconds", "0"));
        var logs = new ArrayList<String>();
        var logger = match.session().plugin().getLogger();
        Handler capture = new Handler() {
            public void publish(LogRecord record) {
                if (record.getLevel() == Level.SEVERE) logs.add(record.getMessage());
            }
            public void flush() {}
            public void close() {}
        };
        var reply = new CompletableFuture<Void>();
        status.reportReply(reply);
        logger.addHandler(capture);
        try {
            match.session().end(List.of());
            match.tick(39);
            assertThat(status.shutdowns()).isEmpty();
            match.tick(1);
            assertThat(status.shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ZERO));
            assertThat(logs).singleElement().asString().contains("flush timed out");
            var json = logs.getFirst();
            var recovered = MatchResult.newBuilder();
            JsonFormat.parser().merge(json.substring(json.indexOf('{')), recovered);
            assertThat(recovered.build()).isEqualTo(status.results().getFirst());
            reply.complete(null);
            match.tick(40);
            assertThat(status.results()).hasSize(1);
            assertThat(status.shutdowns()).hasSize(1);
        } finally {
            logger.removeHandler(capture);
        }
    }

    @Test void recycleBeforeEndInTheSameCallbackWaitsForTheReport() {
        start(Map.of());
        var reply = new CompletableFuture<Void>();
        status.reportReply(reply);
        var game = match.session();
        paper.server().getPluginManager().registerEvents(new Listener() {
            @EventHandler public void change(PhaseChangeEvent event) {
                if (game.state() == GameState.GAME_STATE_IN_GAME) {
                    game.recycle(Duration.ZERO);
                    game.end(List.of());
                }
            }
        }, game.plugin());
        game.transition(phase(GameState.GAME_STATE_IN_GAME));
        match.tick(1);
        assertThat(status.results()).hasSize(1);
        assertThat(status.shutdowns()).isEmpty();
        reply.complete(null);
        assertThat(status.shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ZERO));
    }
}
