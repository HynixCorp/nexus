package us.jcedeno.nexus.core.status;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.client.AgentClient;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.InstanceHeartbeat;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.SessionResult;

/** Thread-safe game status and the main-thread snapshot used by the heartbeat bridge. */
public final class HeartbeatStatus implements ServerStatus {
    private static final String DRAIN_CLOSED = "nexus.drainClosed";
    private final Supplier<ServerContext> context;
    private final AgentClient agent;
    private final Logger logger;
    private final Map<String, String> metadata = new ConcurrentHashMap<>();
    private final AtomicBoolean sending = new AtomicBoolean();
    private final AtomicBoolean heartbeatFailed = new AtomicBoolean();
    private volatile GameState state;
    private volatile int openSlots = -1;
    private volatile boolean drainRequested;
    private DrainAdmissions admissions;

    /** The agent is absent in standalone mode. */
    public HeartbeatStatus(Supplier<ServerContext> context, AgentClient agent, Logger logger) {
        this.context = context;
        this.agent = agent;
        this.logger = logger;
        state = switch (context.get().kind()) {
            case SERVER_KIND_MINIGAME, SERVER_KIND_CUSTOM_GAME -> GameState.GAME_STATE_WAITING;
            default -> GameState.GAME_STATE_UNSPECIFIED;
        };
    }

    /** Installs the managed server's admission gate before the first heartbeat. Call on the server thread. */
    public void installAdmissionGate(Plugin plugin, Component denial) {
        var gate = new DrainAdmissions(this, denial);
        plugin.getServer().getPluginManager().registerEvents(gate, plugin);
        admissions = gate;
    }

    @Override
    public void gameState(GameState state) {
        if (Objects.requireNonNull(state) == GameState.UNRECOGNIZED) {
            throw new IllegalArgumentException("Unknown game state");
        }
        this.state = state;
    }

    @Override
    public GameState gameState() {
        return state;
    }

    @Override
    public void openSlots(int slots) {
        openSlots = Math.max(0, slots);
    }

    @Override
    public void metadata(String key, String value) {
        if (value == null) metadata.remove(key);
        else metadata.put(key, value);
    }

    @Override
    public CompletableFuture<Void> reportMatchResult(MatchResult result) {
        if (agent != null) return agent.reportMatchResult(result);
        logger.info("Standalone match result for " + result.getGameType() + " (" + result.getParticipantsCount() + " players)");
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> reportSessionResult(SessionResult result) {
        return agent == null ? CompletableFuture.completedFuture(null) : agent.reportSessionResult(result);
    }

    @Override
    public CompletableFuture<Void> requestShutdown(String reason, Duration delay) {
        if (delay.isNegative() || delay.compareTo(Duration.ofSeconds(Integer.MAX_VALUE)) > 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid shutdown delay"));
        }
        int seconds = Math.toIntExact(delay.getSeconds() + (delay.getNano() == 0 ? 0 : 1));
        if (agent != null) return agent.requestShutdown(reason, seconds);
        logger.info("Standalone shutdown requested in " + seconds + "s: " + reason);
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public boolean drainRequested() {
        return drainRequested;
    }

    /** Current open slots, capped by available player capacity and suppressed during draining. */
    public int advertisedSlots(int online) {
        int capacity = Math.max(0, context.get().maxPlayers() - online);
        int slots = openSlots;
        return drainRequested ? 0 : slots < 0 ? capacity : Math.min(slots, capacity);
    }

    /** Samples Paper on the server thread, then sends the immutable request using asynchronous HTTP. */
    public void heartbeat(Server server) {
        if (agent == null || !sending.compareAndSet(false, true)) return;
        try {
            double[] tps = server.getTPS();
            InstanceHeartbeat.Builder heartbeat = InstanceHeartbeat.newBuilder()
                .setGameState(state).putAllMetadata(metadata).setMaxPlayers(context.get().maxPlayers())
                .setTps(tps.length > 0 ? tps[0] : 20).setMspt(server.getAverageTickTime());
            heartbeat.removeMetadata(DRAIN_CLOSED);
            if (admissions != null && !admissions.hasPendingLogins() && drainRequested) {
                heartbeat.putMetadata(DRAIN_CLOSED, "true");
            }
            server.getOnlinePlayers().forEach(player -> heartbeat.addPlayers(
                PlayerRef.newBuilder().setUuid(player.getUniqueId().toString()).setName(player.getName())));
            heartbeat.setOpenSlots(advertisedSlots(heartbeat.getPlayersCount()));
            agent.heartbeat(heartbeat.build()).whenComplete((response, failure) -> {
                try {
                    if (failure != null) {
                        heartbeatFailure(failure);
                    } else {
                        heartbeatFailed.set(false);
                        boolean wasDraining = drainRequested;
                        drainRequested = response.getDrainRequested();
                        if (drainRequested != wasDraining) {
                            logger.info(drainRequested ? "The Nexus agent requested a drain"
                                : "The Nexus agent cleared the drain request");
                        }
                    }
                } finally {
                    sending.set(false);
                }
            });
        } catch (RuntimeException e) {
            sending.set(false);
            heartbeatFailure(e);
        }
    }

    private void heartbeatFailure(Throwable failure) {
        if (heartbeatFailed.compareAndSet(false, true)) logger.log(Level.WARNING, "Nexus heartbeat failed", failure);
    }
}
