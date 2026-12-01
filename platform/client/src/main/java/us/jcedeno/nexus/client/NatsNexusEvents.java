package us.jcedeno.nexus.client;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import io.nats.client.Connection;
import io.nats.client.ConnectionListener.Events;
import io.nats.client.Dispatcher;
import io.nats.client.JetStreamApiException;
import io.nats.client.KeyValue;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.KeyValueEntry;
import io.nats.client.api.KeyValueOperation;
import io.nats.client.api.KeyValueWatcher;
import io.nats.client.impl.NatsKeyValueWatchSubscription;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import us.jcedeno.nexus.proto.v1.ServerHeartbeatEvent;

/** Protobuf NATS transport with a local JetStream server status cache. */
public final class NatsNexusEvents implements NexusEvents {
    /** Broker login the control plane issues to one managed server. */
    private static final Pattern PER_SERVER_USER = Pattern.compile("nexus-server-[a-z0-9]([a-z0-9-]*[a-z0-9])?");
    private static final Duration SERVER_TTL = Duration.ofSeconds(30);
    private static final Logger LOGGER = Logger.getLogger(NatsNexusEvents.class.getName());
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
        Thread.ofPlatform().daemon().name("nexus-nats-maintenance").factory());
    private final Set<EventSubscription<?>> subscriptions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Options options;
    private final Runnable onResubscribed;
    private volatile Connection connection;
    private volatile ConcurrentHashMap<String, CachedStatus> statuses = new ConcurrentHashMap<>();
    // Accessed by the maintenance thread. Watch delivery runs on its own dispatcher.
    private Dispatcher dispatcher;
    private volatile StatusWatcher watcher;
    private NatsKeyValueWatchSubscription watchSubscription;
    private boolean bucketUnavailable;
    private boolean resubscribing;
    private boolean resumeNeedsStatusWatch;

    /** Connects in the background. Comma-separated URLs may name multiple NATS nodes. */
    public NatsNexusEvents(String urls) {
        this(optionsForUrls(urls), () -> {});
    }

    /**
     * Connects in the background with the caller's options and listeners. Runs the callback on the
     * maintenance thread after reconnect, once subscriptions are flushed and the server-status KV
     * watch has delivered its snapshot if the watch was previously active or is now available.
     */
    public NatsNexusEvents(Options.Builder options, Runnable onResubscribed) {
        this.options = options.build();
        this.onResubscribed = Objects.requireNonNull(onResubscribed);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.scheduleWithFixedDelay(this::maintain, 0, 3, TimeUnit.SECONDS);
    }

    static Options.Builder optionsForUrls(String urls) {
        String[] servers = Arrays.stream(urls.split(",")).map(String::strip).filter(url -> !url.isEmpty())
            .toArray(String[]::new);
        if (servers.length == 0) throw new IllegalArgumentException("At least one NATS URL is required");
        var options = new Options.Builder().servers(servers).maxReconnects(-1).connectionTimeout(Duration.ofSeconds(1));
        String inboxPrefix = perServerInboxPrefix(servers);
        if (inboxPrefix != null) options.inboxPrefix(inboxPrefix);
        return options;
    }

    /**
     * Returns the reply inbox prefix for a per-server broker login, or {@code null} for any other
     * credentials. The broker lets a {@code nexus-server-<id>} login subscribe to replies only
     * under {@code _INBOX.nexus-server-<id>.}, so requests and key-value watches must use it.
     */
    static String perServerInboxPrefix(String... servers) {
        for (String server : servers) {
            String credentials;
            try {
                credentials = URI.create(server).getUserInfo();
            } catch (IllegalArgumentException malformed) {
                continue;
            }
            if (credentials == null) continue;
            String user = credentials.split(":", 2)[0];
            if (PER_SERVER_USER.matcher(user).matches()) return "_INBOX." + user + ".";
        }
        return null;
    }

    @Override
    public void publish(String subject, Message message) {
        Connection current = connection;
        if (closed.get() || current == null || current.getStatus() == Connection.Status.CLOSED) {
            throw new IllegalStateException("NATS connection is unavailable");
        }
        current.publish(subject, message.toByteArray());
    }

    @Override
    public <M extends Message> Subscription subscribe(String subject, Parser<M> parser, Consumer<M> handler) {
        if (closed.get()) throw new IllegalStateException("NATS event bus is closed");
        EventSubscription<M> registration = new EventSubscription<>(subject, parser, handler);
        subscriptions.add(registration);
        submit(() -> registerSubscriptions(connected(), false));
        if (closed.get()) registration.close();
        return registration;
    }

    @Override
    public Optional<ServerHeartbeatEvent> serverStatus(String serverId) {
        if (closed.get()) return Optional.empty();
        CachedStatus status = statuses.get(serverId);
        return status != null && status.expiresAt().isAfter(Instant.now())
            ? Optional.of(status.event()) : Optional.empty();
    }

    @Override
    public CompletableFuture<List<ServerHeartbeatEvent>> allServerStatuses() {
        if (closed.get()) return CompletableFuture.completedFuture(List.of());
        Instant now = Instant.now();
        return CompletableFuture.completedFuture(statuses.values().stream()
            .filter(status -> status.expiresAt().isAfter(now)).map(CachedStatus::event).toList());
    }

    /** Writes the player location to KV. Call from a worker thread. Missing buckets are tolerated. */
    @Override
    public void putPlayerLocation(PlayerLocation location) {
        Connection current = connected();
        if (current == null) return;
        try {
            current.keyValue(KV_PLAYERS).put(location.getPlayer().getUuid(), location.toByteArray());
        } catch (IOException | JetStreamApiException e) {
            LOGGER.fine("Could not write NATS player location");
        }
    }

    /** Reads a player location from KV. Call from a worker thread. Missing buckets yield empty. */
    @Override
    public Optional<PlayerLocation> playerLocation(String uuid) {
        Connection current = connected();
        if (current == null) return Optional.empty();
        try {
            KeyValueEntry entry = current.keyValue(KV_PLAYERS).get(uuid);
            if (entry == null || entry.getOperation() != KeyValueOperation.PUT) return Optional.empty();
            return Optional.of(PlayerLocation.parseFrom(entry.getValue()));
        } catch (IOException | JetStreamApiException e) {
            LOGGER.fine("Could not read NATS player location");
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        statuses.clear();
        subscriptions.forEach(EventSubscription::close);
        worker.execute(() -> {
            stopWatch();
            Connection current = connection;
            connection = null;
            if (current == null) return;
            try {
                current.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        worker.shutdown();
    }

    private void maintain() {
        if (closed.get()) return;
        try {
            if (connection == null || connection.getStatus() == Connection.Status.CLOSED) {
                if (dispatcher != null) beginResubscribe();
                dispatcher = null;
                subscriptions.forEach(registration -> registration.subscription = null);
                connection = Nats.connectReconnectOnConnect(options);
                connection.addConnectionListener(this::connectionEvent);
            }
            Connection current = connected();
            if (current == null) return;
            if (dispatcher == null) dispatcher = current.createDispatcher();
            boolean subscriptionsReady = registerSubscriptions(current, resubscribing);
            if (watchSubscription == null) startWatch(current);
            if (resubscribing && subscriptionsReady && connected() == current
                && (watcher == null ? !resumeNeedsStatusWatch : watcher.initialized)) {
                resubscribing = false;
                resumeNeedsStatusWatch = false;
                try {
                    onResubscribed.run();
                } catch (RuntimeException e) {
                    LOGGER.warning("NATS resubscription callback failed");
                }
            }
            Instant now = Instant.now();
            statuses.values().removeIf(status -> !status.expiresAt().isAfter(now));
        } catch (IOException e) {
            LOGGER.fine("NATS connection unavailable; retrying");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOGGER.fine("NATS maintenance interrupted; retrying");
        }
    }

    private void connectionEvent(Connection source, Events event) {
        if (event != Events.CONNECTED && event != Events.RESUBSCRIBED) return;
        submit(() -> {
            if (closed.get() || connection != source) return;
            if (event == Events.RESUBSCRIBED && dispatcher != null) beginResubscribe();
            maintain();
        });
    }

    private void beginResubscribe() {
        resubscribing = true;
        resumeNeedsStatusWatch |= watchSubscription != null;
        stopWatch();
    }

    private Connection connected() {
        Connection current = connection;
        return !closed.get() && current != null && current.getStatus() == Connection.Status.CONNECTED ? current : null;
    }

    private void startWatch(Connection current) throws InterruptedException {
        try {
            KeyValue bucket = current.keyValue(KV_SERVERS);
            Duration ttl = bucket.getStatus().getTtl();
            StatusWatcher next = new StatusWatcher(ttl == null || ttl.isZero() ? SERVER_TTL : ttl);
            watcher = next;
            watchSubscription = bucket.watchAll(next);
            bucketUnavailable = false;
        } catch (IOException | JetStreamApiException e) {
            watcher = null;
            if (!bucketUnavailable) LOGGER.fine("NATS server status watch unavailable; retrying");
            bucketUnavailable = true;
        }
    }

    private void stopWatch() {
        watcher = null;
        if (watchSubscription != null) {
            watchSubscription.unsubscribe();
            watchSubscription = null;
        }
    }

    private void attach(EventSubscription<?> registration) {
        if (registration.closed.get() || registration.subscription != null) return;
        try {
            registration.subscription = dispatcher.subscribe(registration.subject, message -> registration.deliver(message.getData()));
        } catch (IllegalArgumentException e) {
            registration.ready.completeExceptionally(e);
            LOGGER.warning("Invalid NATS subscription subject");
            registration.close();
        }
    }

    private boolean registerSubscriptions(Connection current, boolean flushAll) {
        if (current == null || dispatcher == null) return false;
        List<EventSubscription<?>> awaiting = new ArrayList<>();
        for (var registration : subscriptions) {
            attach(registration);
            if (registration.subscription != null && !registration.ready.isDone()) awaiting.add(registration);
        }
        if (awaiting.isEmpty() && !flushAll) return true;
        try {
            // The broker processes SUB before replying to the PING used by flush.
            current.flush(options.getConnectionTimeout());
            if (connected() == current) {
                for (var registration : awaiting) {
                    if (!registration.closed.get()) registration.ready.complete(null);
                }
                return true;
            }
        } catch (TimeoutException | IllegalStateException e) {
            LOGGER.fine("NATS subscription flush interrupted; retrying");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private void submit(Runnable task) {
        if (closed.get()) return;
        try {
            worker.execute(task);
        } catch (RejectedExecutionException e) {
            if (!closed.get()) throw e;
        }
    }

    private final class StatusWatcher implements KeyValueWatcher {
        private final Duration ttl;
        private final ConcurrentHashMap<String, CachedStatus> snapshot = new ConcurrentHashMap<>();
        private volatile boolean initialized;

        private StatusWatcher(Duration ttl) {
            this.ttl = ttl;
        }

        @Override
        public void watch(KeyValueEntry entry) {
            if (closed.get() || watcher != this) return;
            String key = entry.getKey();
            if (entry.getOperation() != KeyValueOperation.PUT) {
                snapshot.remove(key);
                return;
            }
            try {
                ServerHeartbeatEvent event = ServerHeartbeatEvent.parseFrom(entry.getValue());
                if (!key.equals(event.getServerId())) {
                    snapshot.remove(key);
                    LOGGER.warning("NATS server status key does not match heartbeat ID: " + key);
                    return;
                }
                snapshot.put(key, new CachedStatus(event, entry.getCreated().toInstant().plus(ttl)));
            } catch (InvalidProtocolBufferException e) {
                snapshot.remove(key);
                LOGGER.log(Level.WARNING, "Invalid NATS server heartbeat for " + key, e);
            }
        }

        @Override
        public void endOfData() {
            if (!closed.get() && watcher == this) {
                statuses = snapshot;
                initialized = true;
                submit(NatsNexusEvents.this::maintain);
            }
        }
    }

    private final class EventSubscription<M extends Message> implements Subscription {
        private final String subject;
        private final Parser<M> parser;
        private final Consumer<M> handler;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final CompletableFuture<Void> ready = new CompletableFuture<>();
        private io.nats.client.Subscription subscription;

        private EventSubscription(String subject, Parser<M> parser, Consumer<M> handler) {
            this.subject = subject;
            this.parser = parser;
            this.handler = handler;
        }

        private void deliver(byte[] bytes) {
            if (closed.get() || NatsNexusEvents.this.closed.get()) return;
            try {
                handler.accept(parser.parseFrom(bytes));
            } catch (InvalidProtocolBufferException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "NATS handler failed for " + subject, e);
            }
        }

        @Override
        public CompletableFuture<Void> ready() {
            return ready.copy();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            subscriptions.remove(this);
            ready.cancel(false);
            submit(() -> {
                if (dispatcher != null && subscription != null && subscription.isActive()) dispatcher.unsubscribe(subscription);
            });
        }
    }

    private record CachedStatus(ServerHeartbeatEvent event, Instant expiresAt) {}
}
