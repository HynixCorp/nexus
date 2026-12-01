package us.jcedeno.nexus.proxy;

import com.google.protobuf.Timestamp;
import io.nats.client.Connection;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.KeyValueConfiguration;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import static org.assertj.core.api.Assertions.assertThat;

class LocationStoreIntegrationTest {
    @Test
    @SuppressWarnings("try")
    @EnabledIfEnvironmentVariable(named = "NEXUS_TEST_NATS_SERVER", matches = ".+")
    void reversesClaimsBetweenAuthenticatedProxiesAndFencesRefreshAndDelete(@TempDir Path temp) throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = socket.getLocalPort(); }
        var broker = new ProcessBuilder(System.getenv("NEXUS_TEST_NATS_SERVER"), "-js", "-a", "127.0.0.1",
                "-p", String.valueOf(port), "-sd", temp.toString(), "--user", "proxy", "--pass", "test+pw")
                .redirectErrorStream(true).redirectOutput(temp.resolve("broker.log").toFile()).start();
        var options = BrokerOptions.parse("nats://proxy:test%2Bpw@127.0.0.1:" + port).build();
        try (var oldProxy = connect(options); var newProxy = connect(options)) {
            oldProxy.keyValueManagement().create(KeyValueConfiguration.builder().name(NexusEvents.KV_PLAYERS)
                    .ttl(Duration.ofSeconds(60)).build());
            var kv = oldProxy.keyValue(NexusEvents.KV_PLAYERS);
            String key = UUID.randomUUID().toString();
            var oldLogin = PlayerLocation.newBuilder().setPlayer(PlayerRef.newBuilder().setUuid(key))
                    .setProxyId("edge-a").setServerId("lobby").setSessionId("a")
                    .setSessionStartedAt(Timestamp.newBuilder().setSeconds(1)).build();
            var newLogin = oldLogin.toBuilder().setProxyId("edge-b").setServerId("match")
                    .setSessionStartedAt(Timestamp.newBuilder().setSeconds(2)).setSessionId("b").build();
            // Initially absent key, then takeover by a newer login.
            assertThat(LocationStore.write(oldProxy, oldLogin, false)).isTrue();
            assertThat(LocationStore.write(newProxy, newLogin, false)).isTrue();
            assertThat(LocationStore.write(oldProxy, oldLogin, true)).isFalse();
            var legacy = oldLogin.toBuilder().clearSessionId().clearSessionStartedAt().build();
            kv.put(key, legacy.toByteArray());
            assertThat(LocationStore.write(newProxy, newLogin, false)).isTrue();
            assertThat(LocationStore.write(oldProxy, oldLogin, false)).isFalse();
            assertThat(LocationStore.write(oldProxy, oldLogin, true)).isFalse();
            assertThat(PlayerLocation.parseFrom(kv.get(key).getValue())).isEqualTo(newLogin);
            var switchServer = newLogin.toBuilder().setServerId("lobby-2").build();
            assertThat(LocationStore.write(newProxy, switchServer, false)).isTrue();
            assertThat(PlayerLocation.parseFrom(kv.get(key).getValue())).isEqualTo(switchServer);
            assertThat(LocationStore.write(newProxy, switchServer, true)).isTrue();
            assertThat(kv.get(key)).isNull();
            assertThat(LocationStore.write(oldProxy, oldLogin, false)).isFalse();
            var sameInstantLaterId = newLogin.toBuilder().setSessionId("c").build();
            assertThat(LocationStore.write(oldProxy, sameInstantLaterId, false)).isTrue();
            assertThat(LocationStore.write(newProxy, newLogin, true)).isFalse();
        } finally {
            broker.destroy();
            if (!broker.waitFor(3, TimeUnit.SECONDS)) broker.destroyForcibly().waitFor();
        }
    }

    private static Connection connect(Options options) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (true) {
            try { return Nats.connect(options); }
            catch (IOException starting) {
                if (System.nanoTime() >= deadline) throw starting;
                Thread.sleep(50);
            }
        }
    }
}
