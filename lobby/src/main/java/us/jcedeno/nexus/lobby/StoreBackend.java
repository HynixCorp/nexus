package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.EconomyProductKind.*;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.economy.EconomyClient;
import us.jcedeno.nexus.proto.v1.*;

/** Economy operations used by the storefront. */
interface StoreBackend {
    CompletableFuture<ListCatalogResponse> catalog();
    CompletableFuture<EconomyWallet> wallet(String player);
    CompletableFuture<EconomyEntitlements> entitlements(String player);
    CompletableFuture<PurchaseProductResponse> purchase(PurchaseProductRequest request);

    record Managed(EconomyClient client) implements StoreBackend {
        @Override public CompletableFuture<ListCatalogResponse> catalog() { return client.listCatalog(false); }

        @Override public CompletableFuture<EconomyWallet> wallet(String player) { return client.getWallet(UUID.fromString(player)); }

        @Override public CompletableFuture<EconomyEntitlements> entitlements(String player) {
            return client.getEntitlements(UUID.fromString(player));
        }

        @Override public CompletableFuture<PurchaseProductResponse> purchase(PurchaseProductRequest request) {
            return client.purchaseProduct(request);
        }
    }

    final class Standalone implements StoreBackend {
        private final Map<String, EconomyWallet> wallets = new HashMap<>();
        private final Map<PurchaseProductRequest, PurchaseProductResponse> purchases = new HashMap<>();
        private final Map<String, EconomyEntitlements> benefits = new HashMap<>();
        private final ListCatalogResponse catalog = ListCatalogResponse.newBuilder()
            .addProducts(EconomyProduct.newBuilder().setId("spark-trail").setDisplayName("Spark Trail")
                .setDescription("A trail of sparks when you walk.").setKind(ECONOMY_PRODUCT_KIND_COSMETIC)
                .setSlot("walk_trail").setPrice(EconomyPrice.newBuilder().setCoins(100).setGems(10)))
            .addProducts(EconomyProduct.newBuilder().setId("premium-season-1").setDisplayName("Season 1 Premium Pass")
                .setKind(ECONOMY_PRODUCT_KIND_BATTLE_PASS).setSeasonId("season-1")
                .setPrice(EconomyPrice.newBuilder().setGems(50)))
            .addProducts(EconomyProduct.newBuilder().setId("starter-bundle").setDisplayName("Spark Bundle")
                .setKind(ECONOMY_PRODUCT_KIND_BUNDLE).addItemIds("spark-trail")
                .setPrice(EconomyPrice.newBuilder().setGems(12)))
            .addProducts(EconomyProduct.newBuilder().setId("gems-500").setDisplayName("500 Gems")
                .setKind(ECONOMY_PRODUCT_KIND_GEM_PACK).setPackGems(500)
                .setPrice(EconomyPrice.newBuilder().setRealMoney(EconomyMoney.newBuilder().setCurrency("usd").setAmountMinor(499))))
            .addProducts(EconomyProduct.newBuilder().setId("supporter").setDisplayName("Supporter")
                .setKind(ECONOMY_PRODUCT_KIND_SUPPORTER_RANK)
                .setSupporter(SupporterPerks.newBuilder().setRankId("supporter").setDisplayName("Supporter")
                    .setPrefix("<gold>[Supporter]</gold>").setChatColor("gold").setMonthlyGems(100))
                .setPrice(EconomyPrice.newBuilder().setMonthlySubscription(true)
                    .setRealMoney(EconomyMoney.newBuilder().setCurrency("usd").setAmountMinor(499))))
            .build();

        @Override public CompletableFuture<ListCatalogResponse> catalog() { return CompletableFuture.completedFuture(catalog); }

        @Override public synchronized CompletableFuture<EconomyWallet> wallet(String player) {
            return CompletableFuture.completedFuture(wallets.getOrDefault(player, EconomyWallet.newBuilder()
                .setPlayerUuid(player).setCoins(500).setGems(100).build()));
        }

        @Override public synchronized CompletableFuture<EconomyEntitlements> entitlements(String player) {
            return CompletableFuture.completedFuture(benefits.getOrDefault(player, EconomyEntitlements.getDefaultInstance()));
        }

        @Override public synchronized CompletableFuture<PurchaseProductResponse> purchase(PurchaseProductRequest request) {
            var previous = purchases.get(request);
            if (previous != null) return CompletableFuture.completedFuture(previous);
            String player = request.getPlayerUuid();
            EconomyWallet balance = wallet(player).resultNow();
            var item = catalog.getProductsList().stream().filter(product -> product.getId().equals(request.getProductId()))
                .findFirst().orElseThrow();
            if (request.hasExpectedProduct() && !request.getExpectedProduct().equals(item))
                return CompletableFuture.failedFuture(new NexusRpcException("failed_precondition", StorePurchase.STALE_QUOTE));
            boolean coins = request.getCurrency() == EconomyCurrency.ECONOMY_CURRENCY_COINS;
            long price = StorePurchase.amount(item, request.getCurrency());
            if (price <= 0 || price > (coins ? balance.getCoins() : balance.getGems()))
                return CompletableFuture.failedFuture(new NexusRpcException("failed_precondition", "Insufficient balance"));
            var updated = balance.toBuilder();
            if (coins) updated.setCoins(balance.getCoins() - price);
            else updated.setGems(balance.getGems() - price);
            if (item.getKind() == ECONOMY_PRODUCT_KIND_BATTLE_PASS)
                benefits.put(player, EconomyEntitlements.newBuilder().setPlayerUuid(player)
                    .addPremiumSeasonIds(item.getSeasonId()).build());
            var response = PurchaseProductResponse.newBuilder().setWallet(updated).setPurchase(EconomyPurchase.newBuilder()
                .setId(request.getIdempotencyKey()).setProductId(item.getId()).setAmount(price).setCurrency(request.getCurrency())).build();
            wallets.put(player, response.getWallet());
            purchases.put(request, response);
            return CompletableFuture.completedFuture(response);
        }

        synchronized void grant(String player, long coins, long gems) {
            EconomyWallet wallet = wallet(player).resultNow();
            wallets.put(player, wallet.toBuilder().setCoins(wallet.getCoins() + coins).setGems(wallet.getGems() + gems).build());
        }
    }
}
