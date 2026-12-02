package us.jcedeno.nexus.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileRequest;
import us.jcedeno.nexus.proto.v1.GetProgressionProfileResponse;
import us.jcedeno.nexus.proto.v1.ProgressionProfile;
import us.jcedeno.nexus.proto.v1.ProgressionRank;

class BridgeRatingsTest {
    @Test void privateRatingRetriesAfterProxyArrivalAndSelectsTheCurrentQueueAndSeason() throws Exception {
        var player = UUID.randomUUID();
        var requests = new CopyOnWriteArrayList<GetProgressionProfileRequest>();
        var profile = ProgressionProfile.newBuilder().setSeasonId("current")
            .addRanks(rank("bridge", "solo-ranked", "current", 1100))
            .addRanks(rank("bridge", "fours-ranked", "old", 1200))
            .addRanks(rank("duels", "fours-ranked", "current", 1300))
            .addRanks(rank("bridge", "fours-ranked", "current", 1400));
        byte[] present = GetProgressionProfileResponse.newBuilder().setProfile(profile).build().toByteArray();
        byte[] missing = "{\"code\":\"not_found\",\"message\":\"progression profile not found\"}"
            .getBytes(StandardCharsets.UTF_8);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nexus.v1.ProgressionService/GetProgressionProfile", exchange -> {
            try (exchange) {
                requests.add(GetProgressionProfileRequest.parseFrom(exchange.getRequestBody()));
                boolean arrived = requests.size() > 1;
                byte[] body = arrived ? present : missing;
                exchange.getResponseHeaders().set("Content-Type", arrived ? "application/proto" : "application/json");
                exchange.sendResponseHeaders(arrived ? 200 : 404, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (var ratings = new BridgeRatings("fours-ranked", new ProgressionClient(endpoint, "test"))) {
            ratings.load(player).get(10, TimeUnit.SECONDS);

            assertThat(requests).hasSize(2).allSatisfy(request -> {
                assertThat(request.getPlayerUuid()).isEqualTo(player.toString());
                assertThat(request.getActorUuid()).isEqualTo(player.toString());
            });
            assertThat(ratings.rating(player).getRating()).isEqualTo(1400);
        } finally {
            server.stop(0);
        }
    }

    private static ProgressionRank rank(String game, String mode, String season, int rating) {
        return ProgressionRank.newBuilder().setGameType(game).setMode(mode).setSeasonId(season).setRating(rating).build();
    }
}
