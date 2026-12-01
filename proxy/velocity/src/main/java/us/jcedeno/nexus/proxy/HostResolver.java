package us.jcedeno.nexus.proxy;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import us.jcedeno.nexus.proto.v1.ResolveHostRequest;
import us.jcedeno.nexus.proto.v1.ResolveHostResponse;

/** Login entries are scoped to the authenticated identity. Ping traffic never populates login entries. */
final class HostResolver {
    private final Function<ResolveHostRequest, CompletableFuture<ResolveHostResponse>> lookup;
    private final AsyncCache<String, ResolveHostResponse> pings;
    private final AsyncCache<ResolveHostRequest, ResolveHostResponse> logins;

    HostResolver(Function<ResolveHostRequest, CompletableFuture<ResolveHostResponse>> lookup,
                 Duration pingTtl, Duration loginTtl, Ticker ticker) {
        this.lookup = lookup;
        pings = Caffeine.newBuilder().maximumSize(4096).ticker(ticker).expireAfterWrite(pingTtl).buildAsync();
        logins = Caffeine.newBuilder().maximumSize(4096).ticker(ticker).expireAfterWrite(loginTtl).buildAsync();
    }

    CompletableFuture<ResolveHostResponse> ping(String host) {
        return pings.get(host, (key, executor) -> lookup.apply(
                ResolveHostRequest.newBuilder().setHostname(key).setIsPing(true).build()));
    }

    CompletableFuture<ResolveHostResponse> login(String host, UUID player) {
        var request = ResolveHostRequest.newBuilder().setHostname(host).setPlayerUuid(player.toString())
                .setIsLogin(true).build();
        var result = logins.get(request, (key, executor) -> lookup.apply(key));
        result.thenAccept(reply -> {
            if (HostRouting.action(reply) != HostRouting.Action.CONNECT) logins.asMap().remove(request, result);
        });
        return result;
    }

    void invalidate() {
        logins.asMap().clear();
        pings.asMap().clear();
    }
}
