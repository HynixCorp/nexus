package us.jcedeno.nexus.proxy;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.*;
import static org.assertj.core.api.Assertions.assertThat;

class HostResolverTest {
    private final AtomicLong nanos = new AtomicLong();
    private final List<ResolveHostRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<ResolveHostResponse>> replies = new ArrayList<>();
    private final HostResolver resolver = new HostResolver(request -> {
        requests.add(request);
        var reply = new CompletableFuture<ResolveHostResponse>();
        replies.add(reply);
        return reply;
    }, Duration.ofSeconds(5), Duration.ofSeconds(2), nanos::get);
    private static final String HOST = "a.play.example";
    private static final ResolveHostResponse READY = ResolveHostResponse.newBuilder().setServer(
            RoutingTest.server("a", ServerPhase.SERVER_PHASE_READY, 0, 10)).build();

    @Test void coalescesPingsIncludingUnknownHostAndExpiresOnTime() {
        var first = resolver.ping(HOST);
        assertThat(resolver.ping(HOST)).isSameAs(first);
        replies.getFirst().complete(ResolveHostResponse.getDefaultInstance());
        assertThat(resolver.ping(HOST)).isSameAs(first);
        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().getIsPing()).isTrue();
        assertThat(requests.getFirst().getIsLogin()).isFalse();
        nanos.set(Duration.ofSeconds(6).toNanos());
        assertThat(resolver.ping(HOST)).isNotSameAs(first);
    }

    @Test void authorizationsAreScopedToPlayerAndSeparateFromAnonymousPing() {
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        resolver.ping(HOST);
        var a = resolver.login(HOST, alice);
        assertThat(resolver.login(HOST, alice)).isSameAs(a);
        var b = resolver.login(HOST, bob);
        assertThat(requests).hasSize(3);
        assertThat(requests.get(1).getPlayerUuid()).isEqualTo(alice.toString());
        assertThat(requests.get(1).getIsLogin()).isTrue();
        replies.get(1).complete(READY);
        replies.get(2).complete(ResolveHostResponse.newBuilder().setDenyReason("private").build());
        assertThat(resolver.login(HOST, alice)).isSameAs(a);
        assertThat(resolver.login(HOST, bob)).isNotSameAs(b);
        resolver.invalidate();
        assertThat(resolver.login(HOST, alice)).isNotSameAs(a);
    }
}
