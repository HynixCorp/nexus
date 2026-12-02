package us.jcedeno.nexus.cosmetics;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.MessageLite;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.proto.v1.EconomyEntitlements;
import us.jcedeno.nexus.proto.v1.EconomyLoadout;
import us.jcedeno.nexus.proto.v1.EconomyOwnedItem;
import us.jcedeno.nexus.proto.v1.EconomyPrice;
import us.jcedeno.nexus.proto.v1.EconomyProduct;
import us.jcedeno.nexus.proto.v1.EconomyProductKind;
import us.jcedeno.nexus.proto.v1.GetEntitlementsResponse;
import us.jcedeno.nexus.proto.v1.GetInventoryResponse;
import us.jcedeno.nexus.proto.v1.GetLoadoutResponse;
import us.jcedeno.nexus.proto.v1.ListCatalogRequest;
import us.jcedeno.nexus.proto.v1.ListCatalogResponse;
import us.jcedeno.nexus.testing.PaperExtension;

class EconomyOwnershipTest {
    @RegisterExtension static final PaperExtension PAPER = new PaperExtension();

    @Test
    void readsManagedOwnershipEntitlementsAndListedPricesThroughTheSharedClient() throws Exception {
        var catalog = Catalog.load(CatalogTest.yaml());
        var player = UUID.randomUUID();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nexus.v1.EconomyService/", exchange -> {
            try (exchange) {
                if (!"Bearer fixture".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                var route = exchange.getRequestURI().getPath();
                var method = route.substring(route.lastIndexOf('/') + 1);
                switch (method) {
                    case "GetInventory" -> reply(exchange, GetInventoryResponse.newBuilder()
                        .addItems(EconomyOwnedItem.newBuilder().setItemId("ember-burst").setSlot("kill_effect")).build());
                    case "GetLoadout" -> reply(exchange, GetLoadoutResponse.newBuilder().setLoadout(EconomyLoadout.newBuilder()
                        .setPlayerUuid(player.toString()).putEquipped("kill_effect", "ember-burst")).build());
                    case "GetEntitlements" -> reply(exchange, GetEntitlementsResponse.newBuilder()
                        .setEntitlements(EconomyEntitlements.newBuilder().addPremiumSeasonIds("season-1")).build());
                    case "ListCatalog" -> {
                        var request = ListCatalogRequest.parseFrom(exchange.getRequestBody());
                        if (request.getIncludeUnavailable()) {
                            exchange.sendResponseHeaders(400, -1);
                            return;
                        }
                        reply(exchange, ListCatalogResponse.newBuilder().addProducts(product("ember-burst", "kill_effect"))
                            .addProducts(product("snowfall", "kill_effect")).addProducts(product("unshipped", "pet")).build());
                    }
                    default -> exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        server.start();
        try (var provider = new EconomyOwnership(catalog, Map.of(
            "NEXUS_CONTROLPLANE_URL", "http://127.0.0.1:" + server.getAddress().getPort(),
            "NEXUS_AGENT_URL", "http://127.0.0.1:1", "NEXUS_TOKEN", "fixture"))) {
            var snapshot = provider.read(player).get(5, TimeUnit.SECONDS);
            assertThat(snapshot.equipped(catalog, Catalog.Slot.KILL_EFFECT).id()).isEqualTo("ember-burst");
            assertThat(snapshot.entitlements().getPremiumSeasonIdsList()).containsExactly("season-1");
            var prices = provider.offers().get(5, TimeUnit.SECONDS);
            assertThat(prices).containsOnlyKeys("ember-burst");
            assertThat(prices.get("ember-burst").getCoins()).isEqualTo(321);
        } finally {
            server.stop(0);
        }
    }

    private static EconomyProduct product(String id, String slot) {
        return EconomyProduct.newBuilder().setId(id).setSlot(slot).setKind(EconomyProductKind.ECONOMY_PRODUCT_KIND_COSMETIC)
            .setPrice(EconomyPrice.newBuilder().setCoins(321)).build();
    }

    private static void reply(HttpExchange exchange, MessageLite response) throws IOException {
        byte[] bytes = response.toByteArray();
        exchange.getResponseHeaders().set("Content-Type", "application/proto");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
