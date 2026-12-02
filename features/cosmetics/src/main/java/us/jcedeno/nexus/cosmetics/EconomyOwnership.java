package us.jcedeno.nexus.cosmetics;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import us.jcedeno.nexus.client.economy.EconomyClient;
import us.jcedeno.nexus.proto.v1.EconomyOwnedItem;
import us.jcedeno.nexus.proto.v1.EconomyPrice;
import us.jcedeno.nexus.proto.v1.EconomyProduct;
import us.jcedeno.nexus.proto.v1.EconomyProductKind;

final class EconomyOwnership implements OwnershipProvider {
    private final EconomyClient client;
    private final Catalog catalog;

    EconomyOwnership(Catalog catalog, Map<String, String> environment) {
        this.catalog = catalog;
        client = EconomyClient.fromEnvironment(environment);
    }

    @Override
    public CompletableFuture<Snapshot> read(UUID player) {
        if (client == null) return unavailable();
        var inventory = client.getInventory(player);
        var loadout = client.getLoadout(player);
        var entitlements = client.getEntitlements(player);
        return CompletableFuture.allOf(inventory, loadout, entitlements).thenApply(ignored -> {
            var owned = inventory.resultNow().stream().map(EconomyOwnedItem::getItemId).collect(Collectors.toSet());
            return new Snapshot(owned, loadout.resultNow().getEquippedMap(), entitlements.resultNow());
        });
    }

    @Override
    public CompletableFuture<Void> change(UUID player, Catalog.Item item, boolean equip) {
        if (client == null) return unavailable();
        var changed = equip ? client.equipItem(player, item.id()) : client.unequipItem(player, item.slot().id());
        return changed.thenApply(ignored -> null);
    }

    CompletableFuture<Map<String, EconomyPrice>> offers() {
        if (client == null) return unavailable();
        return client.listCatalog(false).thenApply(response -> response.getProductsList().stream()
            .filter(product -> {
                var item = catalog.find(product.getId());
                return item != null && product.getKind() == EconomyProductKind.ECONOMY_PRODUCT_KIND_COSMETIC
                    && product.getSlot().equals(item.slot().id());
            })
            .collect(Collectors.toUnmodifiableMap(EconomyProduct::getId, EconomyProduct::getPrice)));
    }

    private static <T> CompletableFuture<T> unavailable() {
        return CompletableFuture.failedFuture(new IllegalStateException("Economy requires a server credential"));
    }

    @Override
    public void close() {
        if (client != null) client.close();
    }
}
