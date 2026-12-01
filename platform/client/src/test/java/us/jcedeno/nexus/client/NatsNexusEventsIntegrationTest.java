package us.jcedeno.nexus.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.nats.client.Connection;
import io.nats.client.ConnectionListener.Events;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.KeyValueConfiguration;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.proto.v1.BroadcastEvent;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerHeartbeatEvent;

@EnabledIfEnvironmentVariable(named = "NEXUS_TEST_NATS_SERVER", matches = ".+")
class NatsNexusEventsIntegrationTest {
    @TempDir
    Path folder;

    @Test
    @SuppressWarnings("try")
    void waitsForTheBrokerBeforeReportingInitialReadiness() throws Exception {
        int port = availablePort();
        String url = "nats://127.0.0.1:" + port;
        var seen = new CompletableFuture<BroadcastEvent>();
        try (var events = new NatsNexusEvents(url);
             var subscription = events.subscribe(NexusEvents.SUBJECT_BROADCAST, BroadcastEvent.parser(), seen::complete)) {
            var readiness = subscription.ready();
            assertThat(readiness).isNotDone();
            Process nats = start(port);
            try (var publisher = connect(url)) {
                readiness.get(8, TimeUnit.SECONDS);
                var event = BroadcastEvent.newBuilder().setMinimessage("once after readiness").build();
                publisher.publish(NexusEvents.SUBJECT_BROADCAST, event.toByteArray());
                assertThat(seen.get(2, TimeUnit.SECONDS)).isEqualTo(event);
            } finally {
                stop(nats);
            }
        }
    }

    @Test
    @SuppressWarnings("try")
    void cancelsPendingReadinessOnSubscriptionOrBusClose() throws Exception {
        try (var events = new NatsNexusEvents("nats://127.0.0.1:" + availablePort())) {
            var first = events.subscribe(NexusEvents.SUBJECT_BROADCAST, BroadcastEvent.parser(), ignored -> {});
            var second = events.subscribe(NexusEvents.SUBJECT_BROADCAST, BroadcastEvent.parser(), ignored -> {});
            first.close();
            assertThatThrownBy(() -> first.ready().join()).hasCauseInstanceOf(CancellationException.class);
            assertThat(second.ready()).isNotDone();
            events.close();
            assertThatThrownBy(() -> second.ready().join()).hasCauseInstanceOf(CancellationException.class);
        }
    }

    @Test
    @SuppressWarnings("try")
    void preservesCallerOptionsAndSignalsAfterAuthenticatedReconnect() throws Exception {
        int port = availablePort();
        String url = "nats://127.0.0.1:" + port;
        Process nats = start(port, "--user", "proxy", "--pass", "local-test-password");
        var resumed = new CompletableFuture<Optional<ServerHeartbeatEvent>>();
        var eventsRef = new AtomicReference<NatsNexusEvents>();
        var callerConnected = new CompletableFuture<String>();
        var callerResubscribed = new CompletableFuture<Void>();
        var received = new CompletableFuture<BroadcastEvent>();
        var publisherOptions = new Options.Builder().server(url).userInfo("proxy", "local-test-password");
        var options = new Options.Builder().server(url).userInfo("proxy", "local-test-password")
            .connectionName("nexus-proxy-test").maxReconnects(-1).connectionTimeout(Duration.ofSeconds(1))
            .connectionListener((current, event) -> {
                if (event == Events.CONNECTED) callerConnected.complete(current.getOptions().getConnectionName());
                if (event == Events.RESUBSCRIBED) callerResubscribed.complete(null);
            });
        var status = ServerHeartbeatEvent.newBuilder().setServerId("lobby").setRegion("test").build();
        try {
            try (var connected = connect(publisherOptions)) {
                connected.keyValueManagement().create(KeyValueConfiguration.builder().name(NexusEvents.KV_SERVERS).build());
                connected.keyValue(NexusEvents.KV_SERVERS).put("lobby", status.toByteArray());
            }
            try (var events = new NatsNexusEvents(options, () -> resumed.complete(eventsRef.get().serverStatus("lobby")));
                 var subscription = events.subscribe(NexusEvents.SUBJECT_BROADCAST, BroadcastEvent.parser(), received::complete)) {
                eventsRef.set(events);
                subscription.ready().get(8, TimeUnit.SECONDS);
                assertThat(callerConnected.get(2, TimeUnit.SECONDS)).isEqualTo("nexus-proxy-test");
                await(() -> events.serverStatus("lobby").filter(status::equals).isPresent());
                assertThat(resumed).isNotDone();

                stop(nats);
                nats = start(port, "--user", "proxy", "--pass", "local-test-password");
                try (var publisher = connect(publisherOptions)) {
                    assertThat(resumed.get(8, TimeUnit.SECONDS)).contains(status);
                    assertThat(callerResubscribed.get(2, TimeUnit.SECONDS)).isNull();
                    var broadcast = BroadcastEvent.newBuilder().setMinimessage("recovered").build();
                    publisher.publish(NexusEvents.SUBJECT_BROADCAST, broadcast.toByteArray());
                    assertThat(received.get(2, TimeUnit.SECONDS)).isEqualTo(broadcast);
                }
            }
        } finally {
            stop(nats);
        }
    }

    @Test
    @SuppressWarnings("try")
    void watchesLateBucketsExpiresEntriesAndRecoversAfterReconnect() throws Exception {
        int port = availablePort();
        String url = "nats://127.0.0.1:" + port;
        Process nats = start(port);
        try (var events = new NatsNexusEvents(url)) {
            var seen = new AtomicReference<BroadcastEvent>();
            try (var subscription = events.subscribe(NexusEvents.SUBJECT_BROADCAST, BroadcastEvent.parser(), seen::set);
                 var connected = connect(url)) {
                BroadcastEvent first = BroadcastEvent.newBuilder().setMinimessage("before restart").build();
                subscription.ready().get(8, TimeUnit.SECONDS);
                connected.publish(NexusEvents.SUBJECT_BROADCAST, first.toByteArray());
                await(() -> first.equals(seen.get()));
                assertThat(events.allServerStatuses().join()).isEmpty();
                assertThat(events.playerLocation("steve")).isEmpty();

                var management = connected.keyValueManagement();
                management.create(KeyValueConfiguration.builder().name(NexusEvents.KV_SERVERS).ttl(Duration.ofSeconds(2)).build());
                management.create(KeyValueConfiguration.builder().name(NexusEvents.KV_PLAYERS).build());

                var statuses = connected.keyValue(NexusEvents.KV_SERVERS);
                var status = ServerHeartbeatEvent.newBuilder().setServerId("lobby").setRegion("dev").build();
                long start = System.nanoTime();
                while (events.serverStatus("lobby").isEmpty() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(8)) {
                    statuses.put("lobby", status.toByteArray());
                    Thread.sleep(100);
                }
                assertThat(events.allServerStatuses().join()).containsExactly(status);
                await(() -> events.serverStatus("lobby").isEmpty());

                PlayerLocation location = PlayerLocation.newBuilder().setPlayer(PlayerRef.newBuilder().setUuid("steve"))
                    .setServerId("lobby").setProxyId("proxy").build();
                events.putPlayerLocation(location);
                assertThat(events.playerLocation("steve")).contains(location);

                stop(nats);
                assertThat(subscription.ready()).isCompleted();
                nats = start(port);
                try (var reconnected = connect(url)) {
                    BroadcastEvent second = first.toBuilder().setMinimessage("after restart").build();
                    await(() -> publishAndObserve(events, second, seen));
                    var recovered = reconnected.keyValue(NexusEvents.KV_SERVERS);
                    recovered.put("lobby", status.toBuilder().setRegion("restarted").build().toByteArray());
                    await(() -> events.serverStatus("lobby").filter(event -> event.getRegion().equals("restarted")).isPresent());
                    recovered.delete("lobby");
                    await(() -> events.serverStatus("lobby").isEmpty());
                }
            }
        } finally {
            stop(nats);
        }
    }

    private static int availablePort() throws Exception {
        try (var socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private Process start(int port, String... authentication) throws Exception {
        var command = new ArrayList<>(List.of(System.getenv("NEXUS_TEST_NATS_SERVER"),
            "-a", "127.0.0.1", "-p", Integer.toString(port), "-js", "-sd", folder.resolve("js").toString()));
        command.addAll(List.of(authentication));
        return new ProcessBuilder(command)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(folder.resolve("nats.log").toFile())).start();
    }

    private static void stop(Process server) throws InterruptedException {
        server.destroy();
        if (!server.waitFor(3, TimeUnit.SECONDS)) {
            server.destroyForcibly();
            server.waitFor(3, TimeUnit.SECONDS);
        }
    }

    private static Connection connect(String url) throws Exception {
        return connect(new Options.Builder().server(url));
    }

    private static Connection connect(Options.Builder builder) throws Exception {
        AtomicReference<Connection> connection = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        Options options = builder.noReconnect().connectionTimeout(Duration.ofMillis(200)).build();
        try {
            await(() -> {
                try {
                    connection.set(Nats.connect(options));
                    return true;
                } catch (Exception e) {
                    failure.set(e);
                    return false;
                }
            });
        } catch (AssertionError e) {
            if (failure.get() != null) e.addSuppressed(failure.get());
            throw e;
        }
        return connection.get();
    }

    private static boolean publishAndObserve(NatsNexusEvents events, BroadcastEvent event, AtomicReference<BroadcastEvent> seen) {
        if (event.equals(seen.get())) return true;
        try {
            events.publish(NexusEvents.SUBJECT_BROADCAST, event);
        } catch (IllegalStateException unavailable) {
            return false;
        }
        return false;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("NATS condition did not become true");
            Thread.sleep(50);
        }
    }
}
