package us.jcedeno.nexus.proxy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntSupplier;

/** Low-cardinality Prometheus counters, latency summary and local player gauge. */
final class Metrics implements AutoCloseable {
    final LongAdder resolves = new LongAdder();
    final LongAdder nanos = new LongAdder();
    final LongAdder rejected = new LongAdder();
    final LongAdder waking = new LongAdder();
    private final HttpServer http;

    /** Tracks authenticated sessions until their first backend connection or disconnect. */
    static final class InitialJoins<T> {
        private final Set<T> pending = ConcurrentHashMap.newKeySet();
        final LongAdder succeeded = new LongAdder();
        final LongAdder failed = new LongAdder();

        void start(T session) { pending.add(session); }

        void finish(T session, boolean connected) {
            if (pending.remove(session)) (connected ? succeeded : failed).increment();
        }
    }

    Metrics(ProxySettings settings, IntSupplier players, InitialJoins<?> joins) throws IOException {
        if (settings.port() == 0) { http = null; return; }
        http = HttpServer.create(new InetSocketAddress(settings.bind(), settings.port()), 8);
        http.createContext("/metrics", exchange -> {
            try (exchange) {
                if (!exchange.getRequestURI().getPath().equals("/metrics")) { exchange.sendResponseHeaders(404, -1); return; }
                if (!exchange.getRequestMethod().equals("GET")) { exchange.sendResponseHeaders(405, -1); return; }
                var body = ("""
                        # TYPE nexus_proxy_players gauge
                        nexus_proxy_players %d
                        # TYPE nexus_proxy_resolve_seconds summary
                        nexus_proxy_resolve_seconds_count %d
                        nexus_proxy_resolve_seconds_sum %s
                        # TYPE nexus_proxy_wake_requests_total counter
                        nexus_proxy_wake_requests_total %d
                        # TYPE nexus_proxy_transfer_rejections_total counter
                        nexus_proxy_transfer_rejections_total %d
                        # TYPE nexus_proxy_initial_joins_total counter
                        nexus_proxy_initial_joins_total{result="success"} %d
                        nexus_proxy_initial_joins_total{result="failure"} %d
                        """.formatted(players.getAsInt(), resolves.sum(), Double.toString(nanos.sum() / 1e9), waking.sum(), rejected.sum(),
                                joins.succeeded.sum(), joins.failed.sum()))
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        http.start();
    }

    @Override public void close() { if (http != null) http.stop(0); }
}
