package us.jcedeno.nexus.proxy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import us.jcedeno.nexus.proto.v1.*;
import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.proto.v1.ServerPhase.*;

class RoutingTest {
    @ParameterizedTest
    @ValueSource(strings = {"", "127.0.0.1", "127.0.0.1..", "192.168.1.1.", "0x7f.0.0.1", "::1", "[2001:db8::20]",
            "localhost", "PLAY.EXAMPLE.COM.", "2130706433", "1.2.3", "bad..host", "bad host.test"})
    void networkHostsAndAddressesNeverReachResolveHost(String host) {
        assertThat(HostRouting.dedicated(host, Set.of("play.example.com"))).isEmpty();
    }

    @Test void canonicalizesDedicatedAndCustomHosts() {
        assertThat(HostRouting.dedicated("MyWORLD.Play.Example.COM.", Set.of())).contains("myworld.play.example.com");
        assertThat(HostRouting.dedicated("café.example", Set.of())).contains("xn--caf-dma.example");
    }

    @Test void loginDecisionHonorsDenialEvenWhenThereIsAReadyServer() {
        var reply = ResolveHostResponse.newBuilder().setServer(server("one", SERVER_PHASE_READY, 1, 10));
        assertThat(HostRouting.action(reply.build())).isEqualTo(HostRouting.Action.CONNECT);
        assertThat(HostRouting.action(reply.setDenyReason("members only").build())).isEqualTo(HostRouting.Action.DENY);
        assertThat(HostRouting.action(ResolveHostResponse.getDefaultInstance())).isEqualTo(HostRouting.Action.UNKNOWN);
        for (var phase : List.of(SERVER_PHASE_HIBERNATED, SERVER_PHASE_PENDING, SERVER_PHASE_RESTORING, SERVER_PHASE_STARTING)) {
            assertThat(HostRouting.action(reply.clearDenyReason().setServer(server("one", phase, 0, 10)).build()))
                    .isEqualTo(HostRouting.Action.WAIT);
        }
        assertThat(HostRouting.action(reply.setServer(server("one", SERVER_PHASE_DRAINING, 0, 10)).build()))
                .isEqualTo(HostRouting.Action.UNAVAILABLE);
    }

    @Test void usesLiveOccupancyAndOpenSlotsBeforeCatalogCounts() {
        var servers = List.of(server("a", SERVER_PHASE_READY, 9, 10), server("b", SERVER_PHASE_READY, 1, 10),
                server("draining", SERVER_PHASE_DRAINING, 0, 10));
        var live = Map.of("a", heartbeat(1, 9), "b", heartbeat(7, 3));
        assertThat(choose(servers, live, Set.of())).contains("a");
        assertThat(choose(servers, live, Set.of("a"))).contains("b");
        assertThat(choose(servers, Map.of("a", heartbeat(0, 0)), Set.of("b"))).isEmpty();
    }

    @Test void fallsBackToOtherFleetThenLimboAndSkipsFullLobbies() {
        var preferred = server("a", SERVER_PHASE_READY, 8, 10);
        var other = server("b", SERVER_PHASE_READY, 1, 10).toBuilder().setFleet("remote").build();
        var limbo = server("c", SERVER_PHASE_READY, 0, 100).toBuilder().setKind(ServerKind.SERVER_KIND_LIMBO).build();
        var servers = List.of(other, limbo, preferred);
        assertThat(choose(servers, Map.of(), Set.of())).contains("b");
        assertThat(choose(servers, Map.of(), Set.of("a"))).contains("b");
        assertThat(choose(servers, Map.of("b", heartbeat(3, 0)), Set.of())).contains("c");
        assertThat(choose(servers, Map.of("b", heartbeat(5, 5), "c", heartbeat(10, 1)), Set.of())).contains("c");
        assertThat(choose(servers, Map.of("b", heartbeat(5, 5)), Set.of("c"))).isEmpty();
    }

    private static java.util.Optional<String> choose(List<Server> servers, Map<String, InstanceHeartbeat> live, Set<String> excluded) {
        return LobbySelector.choose(servers, live, "lobby", "lobby", 5, excluded);
    }

    static Server server(String id, ServerPhase phase, int online, int max) {
        return Server.newBuilder().setId(id).setGameType("lobby").setFleet("lobby").setKind(ServerKind.SERVER_KIND_LOBBY)
                .setAddress(Address.newBuilder().setHost("127.0.0.1").setPort(25565)).setPhase(phase)
                .setOnlinePlayers(online).setMaxPlayers(max).build();
    }

    private static InstanceHeartbeat heartbeat(int online, int slots) {
        var hb = InstanceHeartbeat.newBuilder().setOpenSlots(slots);
        for (int i = 0; i < online; i++) hb.addPlayers(PlayerRef.newBuilder().setName("player" + i));
        return hb.build();
    }
}
