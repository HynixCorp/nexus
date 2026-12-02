package us.jcedeno.nexus.client.economy;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.proto.v1.CreateEconomyCheckoutRequest;
import us.jcedeno.nexus.proto.v1.CreateEconomyCheckoutResponse;
import us.jcedeno.nexus.proto.v1.EconomyCurrency;
import us.jcedeno.nexus.proto.v1.EconomyEntitlements;
import us.jcedeno.nexus.proto.v1.EconomyLoadout;
import us.jcedeno.nexus.proto.v1.EconomyOwnedItem;
import us.jcedeno.nexus.proto.v1.EconomyWallet;
import us.jcedeno.nexus.proto.v1.EquipItemRequest;
import us.jcedeno.nexus.proto.v1.EquipItemResponse;
import us.jcedeno.nexus.proto.v1.GetEntitlementsRequest;
import us.jcedeno.nexus.proto.v1.GetEntitlementsResponse;
import us.jcedeno.nexus.proto.v1.GetInventoryRequest;
import us.jcedeno.nexus.proto.v1.GetInventoryResponse;
import us.jcedeno.nexus.proto.v1.GetLoadoutRequest;
import us.jcedeno.nexus.proto.v1.GetLoadoutResponse;
import us.jcedeno.nexus.proto.v1.GetWalletRequest;
import us.jcedeno.nexus.proto.v1.GetWalletResponse;
import us.jcedeno.nexus.proto.v1.GiftProductRequest;
import us.jcedeno.nexus.proto.v1.GiftProductResponse;
import us.jcedeno.nexus.proto.v1.ListCatalogRequest;
import us.jcedeno.nexus.proto.v1.ListCatalogResponse;
import us.jcedeno.nexus.proto.v1.ListEconomyPurchasesRequest;
import us.jcedeno.nexus.proto.v1.ListEconomyPurchasesResponse;
import us.jcedeno.nexus.proto.v1.PurchaseProductRequest;
import us.jcedeno.nexus.proto.v1.PurchaseProductResponse;
import us.jcedeno.nexus.proto.v1.SetCreatorCodeRequest;
import us.jcedeno.nexus.proto.v1.SetCreatorCodeResponse;
import us.jcedeno.nexus.proto.v1.UnequipItemRequest;
import us.jcedeno.nexus.proto.v1.UnequipItemResponse;

/** Asynchronous Connect client for the Nexus store, wallet and cosmetic wardrobe. */
public final class EconomyClient implements AutoCloseable {
    /** Invalidates the player's wallet. Payload is an EconomyPlayerChangedEvent. */
    public static final String WALLET_SUBJECT = "nexus.economy.wallet";
    /** Invalidates the player's inventory and loadout. Payload is an EconomyPlayerChangedEvent. */
    public static final String LOADOUT_SUBJECT = "nexus.economy.loadout";
    /** Invalidates the player's entitlements. Payload is an EconomyPlayerChangedEvent. */
    public static final String ENTITLEMENT_SUBJECT = "nexus.economy.entitlement";

    private final ConnectTransport transport;

    /** Creates a client for a control-plane or agent relay endpoint. */
    public EconomyClient(URI endpoint, String token) {
        transport = new ConnectTransport(endpoint, token, Duration.ofSeconds(25));
    }

    /** Creates a signed client or returns null if the environment provides no control-plane identity. */
    public static EconomyClient fromEnvironment(Map<String, String> environment) {
        var access = ControlPlaneAccess.fromEnvironment(environment);
        return access.authorized() ? new EconomyClient(access.url(), access.token()) : null;
    }

    /** Reads a player's coins and gems. */
    public CompletableFuture<EconomyWallet> getWallet(UUID player) {
        return call("GetWallet", GetWalletRequest.newBuilder().setPlayerUuid(player.toString()).build(),
            GetWalletResponse.parser(), true).thenApply(GetWalletResponse::getWallet);
    }

    /** Lists products and available payment methods. */
    public CompletableFuture<ListCatalogResponse> listCatalog(boolean includeUnavailable) {
        return call("ListCatalog", ListCatalogRequest.newBuilder().setIncludeUnavailable(includeUnavailable).build(),
            ListCatalogResponse.parser(), true);
    }

    /** Reads a player's owned cosmetic items. */
    public CompletableFuture<List<EconomyOwnedItem>> getInventory(UUID player) {
        return call("GetInventory", GetInventoryRequest.newBuilder().setPlayerUuid(player.toString()).build(),
            GetInventoryResponse.parser(), true).thenApply(GetInventoryResponse::getItemsList);
    }

    /** Reads a player's equipped cosmetic items by slot. */
    public CompletableFuture<EconomyLoadout> getLoadout(UUID player) {
        return call("GetLoadout", GetLoadoutRequest.newBuilder().setPlayerUuid(player.toString()).build(),
            GetLoadoutResponse.parser(), true).thenApply(GetLoadoutResponse::getLoadout);
    }

    /** Reads the player's active supporter and premium pass entitlements. */
    public CompletableFuture<EconomyEntitlements> getEntitlements(UUID player) {
        return call("GetEntitlements", GetEntitlementsRequest.newBuilder().setPlayerUuid(player.toString()).build(),
            GetEntitlementsResponse.parser(), true).thenApply(GetEntitlementsResponse::getEntitlements);
    }

    /** Equips an owned, eligible cosmetic and returns the resulting loadout. */
    public CompletableFuture<EconomyLoadout> equipItem(UUID player, String itemId) {
        return call("EquipItem", EquipItemRequest.newBuilder().setPlayerUuid(player.toString()).setItemId(itemId).build(),
            EquipItemResponse.parser(), false).thenApply(EquipItemResponse::getLoadout);
    }

    /** Clears the given cosmetic slot. */
    public CompletableFuture<EconomyLoadout> unequipItem(UUID player, String slot) {
        return call("UnequipItem", UnequipItemRequest.newBuilder().setPlayerUuid(player.toString()).setSlot(slot).build(),
            UnequipItemResponse.parser(), false).thenApply(UnequipItemResponse::getLoadout);
    }

    /** Purchases a product with virtual currency. Reuse the key when retrying the same purchase. */
    public CompletableFuture<PurchaseProductResponse> purchaseProduct(UUID player, String productId,
                                                                        EconomyCurrency currency, String key) {
        return purchaseProduct(PurchaseProductRequest.newBuilder().setPlayerUuid(player.toString())
            .setProductId(productId).setCurrency(currency).setIdempotencyKey(key).build());
    }

    /** Purchases a product, optionally binding the debit to the catalog entry the buyer reviewed. */
    public CompletableFuture<PurchaseProductResponse> purchaseProduct(PurchaseProductRequest request) {
        return call("PurchaseProduct", request, PurchaseProductResponse.parser(), true);
    }

    /** Sends a cosmetic gift paid by the giver. Reuse the key on retry. */
    public CompletableFuture<GiftProductResponse> giftProduct(UUID player, UUID recipient, String productId,
                                                                EconomyCurrency currency, String key) {
        return call("GiftProduct", GiftProductRequest.newBuilder().setPlayerUuid(player.toString())
            .setRecipientUuid(recipient.toString()).setProductId(productId).setCurrency(currency)
            .setIdempotencyKey(key).build(), GiftProductResponse.parser(), true);
    }

    /** Creates a hosted checkout session. Reuse the key on retry. */
    public CompletableFuture<String> createEconomyCheckout(UUID player, String productId, String key) {
        return call("CreateEconomyCheckout", CreateEconomyCheckoutRequest.newBuilder().setPlayerUuid(player.toString())
            .setProductId(productId).setIdempotencyKey(key).build(),
            CreateEconomyCheckoutResponse.parser(), true).thenApply(CreateEconomyCheckoutResponse::getCheckoutUrl);
    }

    /** Reads one page of purchases, with an empty page token for the first page. */
    public CompletableFuture<ListEconomyPurchasesResponse> listEconomyPurchases(UUID player, int pageSize, String pageToken) {
        return call("ListEconomyPurchases", ListEconomyPurchasesRequest.newBuilder().setPlayerUuid(player.toString())
            .setPageSize(pageSize).setPageToken(pageToken).build(), ListEconomyPurchasesResponse.parser(), true);
    }

    /** Selects an existing creator referral code, or clears it when the code is empty. */
    public CompletableFuture<String> setCreatorCode(UUID player, String code) {
        return call("SetCreatorCode", SetCreatorCodeRequest.newBuilder().setPlayerUuid(player.toString()).setCode(code).build(),
            SetCreatorCodeResponse.parser(), false).thenApply(SetCreatorCodeResponse::getCode);
    }

    private <T extends MessageLite> CompletableFuture<T> call(String method, MessageLite request, Parser<T> parser,
                                                               boolean retryable) {
        return transport.call("EconomyService", method, request, parser, retryable);
    }

    /** Closes the transport and cancels in-flight calls. */
    @Override
    public void close() {
        transport.close();
    }
}
