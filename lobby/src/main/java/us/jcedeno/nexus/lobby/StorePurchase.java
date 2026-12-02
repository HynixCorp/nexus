package us.jcedeno.nexus.lobby;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.proto.v1.EconomyCurrency;
import us.jcedeno.nexus.proto.v1.EconomyProduct;
import us.jcedeno.nexus.proto.v1.PurchaseProductRequest;
import us.jcedeno.nexus.proto.v1.PurchaseProductResponse;

/** A displayed virtual-currency offer, with a stable retry key. */
record StorePurchase(EconomyProduct product, EconomyCurrency currency, PurchaseProductRequest request) {
    static final String STALE_QUOTE = "catalog product has changed since confirmation";

    static StorePurchase quote(String player, EconomyProduct product, EconomyCurrency currency) {
        if (amount(product, currency) <= 0) throw new IllegalArgumentException("Currency is not offered");
        return new StorePurchase(product, currency, PurchaseProductRequest.newBuilder().setPlayerUuid(player)
            .setProductId(product.getId()).setCurrency(currency).setExpectedProduct(product)
            .setIdempotencyKey(UUID.randomUUID().toString()).build());
    }

    static long amount(EconomyProduct product, EconomyCurrency currency) {
        return switch (currency) {
            case ECONOMY_CURRENCY_COINS -> product.getPrice().getCoins();
            case ECONOMY_CURRENCY_GEMS -> product.getPrice().getGems();
            default -> 0;
        };
    }

    CompletableFuture<PurchaseProductResponse> submit(StoreBackend backend) {
        return backend.purchase(request);
    }
}
