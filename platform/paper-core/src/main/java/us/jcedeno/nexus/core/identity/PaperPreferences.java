package us.jcedeno.nexus.core.identity;

import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.preferences.PreferencesClient;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.proto.v1.PreferenceScope;

/** Loads player settings at join and debounces optimistic saves. Call its public methods on the server thread. */
public final class PaperPreferences implements Listener, AutoCloseable {
    private static final List<Long> JOIN_RETRY_TICKS = List.of(20L, 100L);
    private final Plugin plugin;
    private final Backend backend;
    private final Runnable closeBackend;
    private final long debounceTicks;
    private final Set<Watch> watches = new HashSet<>();

    /** Starts the helper with the current workload credential. Returns null when no credential is available. */
    public static PaperPreferences start(Plugin plugin, Map<String, String> environment) {
        var client = PreferencesClient.fromEnvironment(environment);
        if (client == null) return null;
        var options = plugin.getConfig();
        return new PaperPreferences(plugin, new Backend() {
            @Override public CompletableFuture<ListPreferencesResponse> list(PreferenceScope scope) {
                return client.list(scope);
            }

            @Override public CompletableFuture<PreferenceDocument> put(
                PreferenceScope scope, int slot, ByteString data, long version
            ) {
                return client.put(scope, slot, data, version);
            }
        }, client::close, Math.clamp(options.getLong("preferences.debounce-ticks", 10), 1, 100));
    }

    interface Backend {
        CompletableFuture<ListPreferencesResponse> list(PreferenceScope scope);
        CompletableFuture<PreferenceDocument> put(PreferenceScope scope, int slot, ByteString data, long version);
    }

    PaperPreferences(Plugin plugin, Backend backend, Runnable closeBackend, long debounceTicks) {
        this.plugin = plugin;
        this.backend = backend;
        this.closeBackend = closeBackend;
        this.debounceTicks = debounceTicks;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    /** Watches a namespace for online players. The game receives load and revalidation results on the server thread. */
    public Watch watch(Plugin owner, String namespace, BiConsumer<Player, ListPreferencesResponse> loaded,
                       BiConsumer<Player, Throwable> failed) {
        var watch = new Watch(owner, namespace, loaded, failed);
        watches.add(watch);
        plugin.getServer().getOnlinePlayers().forEach(watch::join);
        return watch;
    }

    /** Loads namespaces for newly admitted players. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        for (Watch watch : List.copyOf(watches)) watch.join(event.getPlayer());
    }

    /** Dispatches pending saves at departure. The control plane still verifies current presence. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        for (Watch watch : List.copyOf(watches)) watch.quit(event.getPlayer());
    }

    /** Releases watchers as their owning plugins shut down. */
    @EventHandler
    public void onDisable(PluginDisableEvent event) {
        for (Watch watch : List.copyOf(watches)) {
            if (watch.owner == event.getPlugin()) watch.close();
        }
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        for (Watch watch : List.copyOf(watches)) watch.close();
        closeBackend.run();
    }

    private <T> CompletableFuture<T> rpc(Supplier<CompletableFuture<T>> operation) {
        return CompletableFuture.supplyAsync(operation).thenCompose(future -> future);
    }

    /** Access to one registered namespace. Reads and saves use the current player connection. */
    public final class Watch implements AutoCloseable {
        private final Plugin owner;
        private final String namespace;
        private final BiConsumer<Player, ListPreferencesResponse> loaded;
        private final BiConsumer<Player, Throwable> failed;
        private final Map<UUID, Session> sessions = new HashMap<>();
        private final Map<UUID, Session> departing = new HashMap<>();

        private Watch(Plugin owner, String namespace, BiConsumer<Player, ListPreferencesResponse> loaded,
                      BiConsumer<Player, Throwable> failed) {
            this.owner = owner;
            this.namespace = namespace;
            this.loaded = loaded;
            this.failed = failed;
        }

        /** Returns the last authoritative result, empty until this connection has completed a read. */
        public Optional<ListPreferencesResponse> snapshot(Player player) {
            Session session = session(player);
            if (session == null || session.loading || session.writableSlots == 0) return Optional.empty();
            var result = ListPreferencesResponse.newBuilder().setWritableSlots(session.writableSlots);
            session.documents.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> result.addDocuments(entry.getValue()));
            return Optional.of(result.build());
        }

        /** Queues a save. Calls for the same slot in one debounce window share the latest value and receipt. */
        public CompletableFuture<PreferenceDocument> save(Player player, int slot, ByteString data) {
            Session session = session(player);
            if (session == null || session.loading || session.writableSlots == 0) {
                return CompletableFuture.failedFuture(new IllegalStateException("Preferences have not loaded"));
            }
            if (slot < 0 || slot >= session.writableSlots || data.size() > 16 * 1024) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid preference slot or size"));
            }
            Write pending = session.pending.computeIfAbsent(slot, ignored -> new Write());
            pending.data = data;
            cancelTimer(session);
            session.timer = plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                session.timer = null;
                dispatch(session);
            }, debounceTicks);
            return pending.receipt.copy();
        }

        /** Dispatches queued writes now and returns their receipts as a single asynchronous completion. */
        public CompletableFuture<Void> flush(Player player) {
            Session session = session(player);
            if (session == null) return CompletableFuture.completedFuture(null);
            var receipts = new ArrayList<CompletableFuture<?>>();
            if (session.inFlight != null) receipts.add(session.inFlight.receipt);
            session.pending.values().forEach(write -> receipts.add(write.receipt));
            cancelTimer(session);
            dispatch(session);
            return CompletableFuture.allOf(receipts.toArray(CompletableFuture[]::new));
        }

        private Session session(Player player) {
            Session session = sessions.get(player.getUniqueId());
            return session != null && session.player == player ? session : null;
        }

        private void join(Player player) {
            var session = new Session(player, PreferencesClient.player(player.getUniqueId(), namespace));
            UUID id = player.getUniqueId();
            Session previous = sessions.put(id, session);
            if (previous != null) cancel(previous);
            Session left = departing.remove(id);
            if (left != null) cancel(left);
            read(session, 0);
        }

        private void read(Session session, int attempt) {
            session.loading = true;
            var request = rpc(() -> backend.list(session.scope));
            Schedulers.onMain(plugin, request, (result, error) -> {
                if (session(session.player) != session) return;
                session.loading = false;
                if (error != null) {
                    if (attempt < JOIN_RETRY_TICKS.size() && rpcCode(error, "permission_denied")) {
                        session.loading = true;
                        session.timer = plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                            session.timer = null;
                            read(session, attempt + 1);
                        }, JOIN_RETRY_TICKS.get(attempt));
                    } else {
                        session.writableSlots = 0;
                        failed.accept(session.player, error);
                    }
                    return;
                }
                session.documents.clear();
                result.getDocumentsList().forEach(doc -> session.documents.put(doc.getSlot(), doc));
                session.writableSlots = result.getWritableSlots();
                loaded.accept(session.player, result);
            });
        }

        private void quit(Player player) {
            Session session = session(player);
            if (session == null) return;
            UUID id = player.getUniqueId();
            sessions.remove(id);
            cancelTimer(session);
            if (session.inFlight == null && session.pending.isEmpty()) return;
            departing.put(id, session);
            dispatch(session);
        }

        private void dispatch(Session session) {
            if (session.inFlight != null || session.pending.isEmpty()) return;
            var entry = session.pending.pollFirstEntry();
            int slot = entry.getKey();
            Write write = entry.getValue();
            session.inFlight = write;
            long version = session.documents.getOrDefault(slot, PreferenceDocument.getDefaultInstance()).getVersion();
            var request = rpc(() -> backend.put(session.scope, slot, write.data, version));
            Schedulers.onMain(plugin, request, (result, error) -> {
                session.inFlight = null;
                if (error != null) {
                    List<Write> dropped = List.copyOf(session.pending.values());
                    session.pending.clear();
                    cancelTimer(session);
                    departing.remove(session.player.getUniqueId(), session);
                    if (session(session.player) == session) {
                        read(session, JOIN_RETRY_TICKS.size());
                    }
                    dropped.forEach(pending -> pending.receipt.completeExceptionally(error));
                    write.receipt.completeExceptionally(error);
                    return;
                }
                session.documents.put(slot, result);
                write.receipt.complete(result);
                if (session.pending.isEmpty()) departing.remove(session.player.getUniqueId(), session);
                else if (session.timer == null) dispatch(session);
            }).exceptionally(disabled -> {
                write.receipt.completeExceptionally(disabled);
                return null;
            });
        }

        /** Detaches this namespace and cancels unsent writes. Call flush before closing while the owner is active. */
        @Override
        public void close() {
            watches.remove(this);
            var current = new ArrayList<>(sessions.values());
            current.addAll(departing.values());
            sessions.clear();
            departing.clear();
            current.forEach(this::cancel);
        }

        private void cancel(Session session) {
            cancelTimer(session);
            var stopped = new CancellationException("Preference watcher closed");
            var pending = List.copyOf(session.pending.values());
            session.pending.clear();
            pending.forEach(write -> write.receipt.completeExceptionally(stopped));
            if (session.inFlight != null) session.inFlight.receipt.completeExceptionally(stopped);
        }
    }

    private static boolean rpcCode(Throwable error, String code) {
        Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
            ? error.getCause() : error;
        return cause instanceof NexusRpcException rpc && rpc.code().equals(code);
    }

    private static void cancelTimer(Session session) {
        if (session.timer != null) session.timer.cancel();
        session.timer = null;
    }

    private static final class Session {
        private final Player player;
        private final PreferenceScope scope;
        private final Map<Integer, PreferenceDocument> documents = new HashMap<>();
        private final LinkedHashMap<Integer, Write> pending = new LinkedHashMap<>();
        private boolean loading;
        private int writableSlots;
        private BukkitTask timer;
        private Write inFlight;

        private Session(Player player, PreferenceScope scope) {
            this.player = player;
            this.scope = scope;
        }
    }

    private static final class Write {
        private final CompletableFuture<PreferenceDocument> receipt = new CompletableFuture<>();
        private ByteString data;
    }
}
