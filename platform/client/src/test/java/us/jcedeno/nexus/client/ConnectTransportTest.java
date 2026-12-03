package us.jcedeno.nexus.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import us.jcedeno.nexus.proto.v1.CreateServerRequest;
import us.jcedeno.nexus.proto.v1.GetServerRequest;
import us.jcedeno.nexus.proto.v1.GetServerResponse;
import us.jcedeno.nexus.proto.v1.ResolveHostRequest;
import us.jcedeno.nexus.proto.v1.Server;

class ConnectTransportTest {
    private static final String SERVICE = "/nexus.v1.ServerService/";
    private static final byte[] UNAVAILABLE = "{\"code\":\"unavailable\",\"message\":\"temporary\"}".getBytes(StandardCharsets.UTF_8);
    private HttpServer server;
    private URI base;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void postsBinaryProtobufWithBearerVersionAndDeadline() throws Exception {
        var received = new AtomicReference<GetServerRequest>();
        var headers = new AtomicReference<com.sun.net.httpserver.Headers>();
        var requestMethod = new AtomicReference<String>();
        Server expected = Server.newBuilder().setId("snowy").setDisplayName("Snowy").build();
        server.createContext(SERVICE + "GetServer", exchange -> {
            requestMethod.set(exchange.getRequestMethod());
            headers.set(exchange.getRequestHeaders());
            received.set(GetServerRequest.parseFrom(exchange.getRequestBody().readAllBytes()));
            respond(exchange, 200, "application/proto", GetServerResponse.newBuilder().setServer(expected).build().toByteArray());
        });

        try (var client = new HttpControlPlaneClient(base, "test-token")) {
            assertThat(client.getServer("snowy").get(3, TimeUnit.SECONDS)).isEqualTo(expected);
        }
        assertThat(requestMethod.get()).isEqualTo("POST");
        assertThat(received.get().getId()).isEqualTo("snowy");
        assertThat(headers.get().getFirst("Authorization")).isEqualTo("Bearer test-token");
        assertThat(headers.get().getFirst("Content-Type")).isEqualTo("application/proto");
        assertThat(headers.get().getFirst("Connect-Protocol-Version")).isEqualTo("1");
        assertThat(Integer.parseInt(headers.get().getFirst("Connect-Timeout-Ms"))).isBetween(1, 4_000);
    }

    @Test
    void decodesConnectErrorsWithoutRetryingPermanentFailures() throws Exception {
        var attempts = new AtomicInteger();
        server.createContext(SERVICE + "GetServer", exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 404, "application/json",
                "{\"code\":\"not_found\",\"message\":\"No server: \\\"missing\\\"\"}".getBytes(StandardCharsets.UTF_8));
        });
        try (var client = new HttpControlPlaneClient(base, "")) {
            var failure = assertThrows(ExecutionException.class, () -> client.getServer("missing").get(3, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(NexusRpcException.class, error -> {
                assertThat(error.code()).isEqualTo("not_found");
                assertThat(error.httpStatus()).isEqualTo(404);
                assertThat(error).hasMessage("No server: \"missing\"");
            });
        }
        assertThat(attempts).hasValue(1);
    }

    @Test
    void usesTheConnectFallbackCodeForAnIntermediaryError() throws Exception {
        server.createContext(SERVICE + "GetServer", exchange ->
            respond(exchange, 404, "text/html", "<h1>Route missing</h1>".getBytes(StandardCharsets.UTF_8)));
        try (var client = new HttpControlPlaneClient(base, "")) {
            var failure = assertThrows(ExecutionException.class, () -> client.getServer("snowy").get(3, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(NexusRpcException.class, error -> {
                assertThat(error.code()).isEqualTo("unimplemented");
                assertThat(error).hasMessage("RPC returned HTTP 404");
            });
        }
    }

    @Test
    void retriesTransientReadsWhileProtectingMutationsAndWakingResolutions() throws Exception {
        var reads = new AtomicInteger();
        var writes = new AtomicInteger();
        var resolutions = new AtomicInteger();
        server.createContext(SERVICE + "GetServer", exchange -> {
            if (reads.incrementAndGet() < 3) {
                respond(exchange, 503, "application/json", UNAVAILABLE);
            } else {
                respond(exchange, 200, "application/proto", GetServerResponse.newBuilder()
                    .setServer(Server.newBuilder().setId("live")).build().toByteArray());
            }
        });
        server.createContext(SERVICE + "CreateServer", exchange -> {
            writes.incrementAndGet();
            respond(exchange, 503, "application/json", UNAVAILABLE);
        });
        server.createContext(SERVICE + "ResolveHost", exchange -> {
            resolutions.incrementAndGet();
            respond(exchange, 503, "application/json", UNAVAILABLE);
        });
        try (var client = new HttpControlPlaneClient(base, "")) {
            assertThat(client.getServer("live").get(3, TimeUnit.SECONDS).getId()).isEqualTo("live");
            assertThrows(ExecutionException.class, () -> client.createServer(CreateServerRequest.getDefaultInstance()).get(3, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class, () -> client.resolveHost(ResolveHostRequest.newBuilder().setIsLogin(true).build())
                .get(3, TimeUnit.SECONDS));
        }
        assertThat(reads).hasValue(3);
        assertThat(writes).hasValue(1);
        assertThat(resolutions).hasValue(1);
    }

    @Test
    void timesOutAnIncompleteResponseBody() throws Exception {
        server.createContext(SERVICE + "GetServer", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/proto");
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write(10);
                exchange.getResponseBody().flush();
                Thread.sleep(Duration.ofSeconds(2));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (var client = new HttpControlPlaneClient(base, "", Duration.ofMillis(300))) {
            var failure = assertThrows(ExecutionException.class, () -> client.getServer("slow").get(1, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(NexusRpcException.class,
                error -> assertThat(error.code()).isEqualTo("deadline_exceeded"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsOversizedResponsesBeforeTheBodyEnds(boolean declaresLength) throws Exception {
        var finishBody = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        int status = declaresLength ? 200 : 503;
        server.createContext(SERVICE + "GetServer", exchange -> {
            attempts.incrementAndGet();
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", declaresLength ? "application/proto" : "application/json");
                exchange.sendResponseHeaders(status, declaresLength ? 4096 : 0);
                if (declaresLength) {
                    exchange.getResponseBody().write(0);
                    exchange.getResponseBody().flush();
                } else {
                    exchange.getResponseBody().write(new byte[32]);
                    exchange.getResponseBody().flush();
                    exchange.getResponseBody().write(new byte[33]);
                    exchange.getResponseBody().flush();
                }
                finishBody.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (var client = new HttpControlPlaneClient(base, "", Duration.ofSeconds(5), 64)) {
            var failure = assertThrows(ExecutionException.class, () -> client.getServer("large").get(2, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(NexusRpcException.class, error -> {
                assertThat(error.code()).isEqualTo("resource_exhausted");
                assertThat(error.httpStatus()).isEqualTo(status);
            });
            assertThat(attempts).hasValue(1);
        } finally {
            finishBody.countDown();
        }
    }

    @Test
    void slowRequestsHaveBoundedAdmissionAndCapacityRecovers() throws Exception {
        var release = new CountDownLatch(1);
        server.createContext(SERVICE + "GetServer", exchange -> {
            try {
                release.await(3, TimeUnit.SECONDS);
                respond(exchange, 200, "application/proto", GetServerResponse.getDefaultInstance().toByteArray());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        try (var transport = new ConnectTransport(base, "", Duration.ofSeconds(5), 1024, 1)) {
            var pending = transport.call("ServerService", "GetServer", GetServerRequest.getDefaultInstance(),
                GetServerResponse.parser(), true);
            var excess = transport.call("ServerService", "GetServer", GetServerRequest.getDefaultInstance(),
                GetServerResponse.parser(), true);
            assertThat(excess).isCompletedExceptionally();
            assertThat(assertThrows(ExecutionException.class, excess::get).getCause())
                .isInstanceOfSatisfying(NexusRpcException.class, e -> assertThat(e.code()).isEqualTo("resource_exhausted"));
            release.countDown();
            pending.get(3, TimeUnit.SECONDS);
            transport.call("ServerService", "GetServer", GetServerRequest.getDefaultInstance(),
                GetServerResponse.parser(), true).get(3, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @Test
    void acceptsAResponseExactlyAtTheLimit() throws Exception {
        var expected = Server.newBuilder().setId("exact").build();
        byte[] bytes = GetServerResponse.newBuilder().setServer(expected).build().toByteArray();
        server.createContext(SERVICE + "GetServer", exchange -> respond(exchange, 200, "application/proto", bytes));
        try (var client = new HttpControlPlaneClient(base, "", Duration.ofSeconds(2), bytes.length)) {
            assertThat(client.getServer("exact").get(2, TimeUnit.SECONDS)).isEqualTo(expected);
        }
    }

    private static void respond(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
