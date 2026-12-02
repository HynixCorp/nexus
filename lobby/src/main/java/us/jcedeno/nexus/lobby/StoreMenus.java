package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.EconomyCurrency.*;
import static us.jcedeno.nexus.proto.v1.EconomyProductKind.*;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.*;

/** Category and product menus, wallet cache, and native purchase confirmation. */
final class StoreMenus {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;
    private final StoreBackend backend;
    private final AsyncCache<String, ListCatalogResponse> catalogs = new AsyncCache<>(Duration.ofSeconds(15));
    private final Map<String, StorePurchase> pending = new HashMap<>();

    StoreMenus(LobbyPlugin plugin, StoreBackend backend) {
        this.plugin = plugin;
        this.ui = plugin.ui;
        this.backend = backend;
    }

    void home(Player player) {
        ui.open(player, ui.screen(player, "store", null, screen -> {
            screen.tile("wallet", 4, Material.SUNFLOWER, walletLine(player), List.of(), null);
            category(screen, "supporters", 20, Material.NETHER_STAR, ECONOMY_PRODUCT_KIND_SUPPORTER_RANK);
            category(screen, "gems", 21, Material.AMETHYST_SHARD, ECONOMY_PRODUCT_KIND_GEM_PACK);
            screen.action("cosmetics", 22, Material.ARMOR_STAND, "store.cosmetics", () -> slots(player));
            category(screen, "bundles", 23, Material.BUNDLE, ECONOMY_PRODUCT_KIND_BUNDLE);
            category(screen, "pass", 24, Material.WRITABLE_BOOK, ECONOMY_PRODUCT_KIND_BATTLE_PASS);
            screen.action("compare", 49, Material.BOOK, "store.compare", () -> compare(player));
            StorePurchase unresolved = pending.get(LobbyPlayers.id(player));
            if (unresolved != null) screen.action("retry", 53, Material.CLOCK, "store.retry",
                () -> confirmRetry(player, unresolved, () -> home(player)));
        }));
    }

    private void category(LobbyUi.Screen screen, String key, int slot, Material icon, EconomyProductKind kind) {
        Player player = screen.player;
        screen.action(key, slot, icon, "store." + key, () -> products(player, 0,
            product -> product.getKind() == kind, () -> home(player)));
    }

    void premium(Player player, String season, Runnable back) {
        products(player, 0, product -> product.getKind() == ECONOMY_PRODUCT_KIND_BATTLE_PASS
            && product.getSeasonId().equals(season), back);
    }

    private void slots(Player player) {
        ui.load(player, "cosmetic-slots", () -> home(player), this::catalog, (screen, catalog) -> {
            var slots = catalog.getProductsList().stream().filter(item -> item.getKind() == ECONOMY_PRODUCT_KIND_COSMETIC)
                .map(EconomyProduct::getSlot).distinct().sorted().toList();
            for (int i = 0; i < Math.min(slots.size(), LobbyUi.GRID.size()); i++) {
                String slot = slots.get(i);
                screen.tile("slot-" + slot, LobbyUi.GRID.get(i), Material.ARMOR_STAND,
                    ui.text(player, "store.slot", "slot", LobbyUi.label(slot)), List.of(),
                    () -> products(player, 0, item -> item.getKind() == ECONOMY_PRODUCT_KIND_COSMETIC
                        && item.getSlot().equals(slot), () -> slots(player)));
            }
            if (slots.isEmpty()) screen.notice(Material.BARRIER, "store.empty");
        });
    }

    private void products(Player player, int page, Predicate<EconomyProduct> filter, Runnable back) {
        ui.load(player, "store-products", back, this::catalog, (screen, catalog) -> {
            List<EconomyProduct> all = catalog.getProductsList().stream().filter(filter).toList();
            List<EconomyProduct> entries = DirectoryQuery.slice(all, page, LobbyUi.GRID.size());
            Map<String, String> names = new LinkedHashMap<>();
            catalog.getProductsList().forEach(item -> names.put(item.getId(), item.getDisplayName()));
            for (int i = 0; i < entries.size(); i++) {
                EconomyProduct product = entries.get(i);
                screen.tile("product-" + product.getId(), LobbyUi.GRID.get(i), icon(product),
                    ui.text(player, "store.product", "product", product.getDisplayName()), details(player, product, names),
                    () -> product(player, product, names, catalog.getCheckoutEnabled(),
                        () -> products(player, page, filter, back)));
            }
            if (entries.isEmpty()) screen.notice(Material.BARRIER, "store.empty");
            screen.pager(page + 1, page > 0 ? () -> products(player, page - 1, filter, back) : null,
                (page + 1) * LobbyUi.GRID.size() < all.size() ? () -> products(player, page + 1, filter, back) : null);
        });
    }

    private void product(Player player, EconomyProduct product, Map<String, String> names, boolean checkout, Runnable back) {
        ui.open(player, ui.screen(player, "store-product", back, screen -> {
            screen.tile("contents", 13, icon(product), ui.text(player, "store.product", "product", product.getDisplayName()),
                details(player, product, names), null);
            virtualPrice(screen, 21, product, names, ECONOMY_CURRENCY_COINS, Material.GOLD_NUGGET, back);
            virtualPrice(screen, 22, product, names, ECONOMY_CURRENCY_GEMS, Material.AMETHYST_SHARD, back);
            if (product.getPrice().hasRealMoney()) {
                String url = checkout ? productUrl(plugin.getConfig().getString("store.web-origin", ""), product.getId()) : "";
                screen.tile("web", 23, Material.PAPER, realPrice(player, product),
                    List.of(ui.text(player, url.isBlank() ? "store.web-unavailable" : "store.web-only")),
                    url.isBlank() ? null : () -> player.sendMessage(ui.text(player, "store.open-web", "product", product.getDisplayName())
                        .clickEvent(ClickEvent.openUrl(url))));
            }
        }));
    }

    private void virtualPrice(LobbyUi.Screen screen, int slot, EconomyProduct product, Map<String, String> names,
                              EconomyCurrency currency, Material icon, Runnable back) {
        long amount = StorePurchase.amount(product, currency);
        if (amount <= 0) return;
        Player player = screen.player;
        Component price = virtualPrice(player, currency, amount);
        screen.tile(currency.name(), slot, icon, price, List.of(ui.text(player, "store.review")),
            () -> confirmation(player, product, names, currency, price, back));
    }

    private void confirmation(Player player, EconomyProduct product, Map<String, String> names, EconomyCurrency currency,
                              Component price, Runnable back) {
        var session = plugin.players.session(player);
        if (session == null || session.mutation) return;
        StorePurchase unresolved = pending.get(LobbyPlayers.id(player));
        if (unresolved != null) {
            confirmRetry(player, unresolved, back);
            return;
        }
        StorePurchase quote = StorePurchase.quote(LobbyPlayers.id(player), product, currency);
        var body = new ArrayList<>(contents(player, product, names));
        body.addFirst(ui.text(player, "store.product", "product", product.getDisplayName()));
        body.add(price);
        ui.dialog(player, ui.text(player, "store.confirm"), body, List.of(), "store.buy",
            ignored -> buy(player, quote, false), back);
    }

    private void confirmRetry(Player player, StorePurchase quote, Runnable back) {
        ui.dialog(player, ui.text(player, "store.confirm"), List.of(ui.text(player, "store.pending",
            "product", quote.product().getDisplayName()), virtualPrice(player, quote.currency(),
                StorePurchase.amount(quote.product(), quote.currency()))),
            List.of(), "store.retry", ignored -> buy(player, quote, true), back);
    }

    private void buy(Player player, StorePurchase quote, boolean retry) {
        var session = plugin.players.session(player);
        String id = LobbyPlayers.id(player);
        if (session == null || (retry ? !quote.equals(pending.get(id)) : pending.containsKey(id))) {
            ui.say(player, "nav.busy");
            return;
        }
        plugin.mutate(player, () -> {
            pending.put(id, quote);
            var purchase = quote.submit(backend);
            return purchase.whenComplete((result, error) -> plugin.main(() -> {
                if (error == null || definitive(error)) pending.remove(id, quote);
            }));
        }, result -> {
            if (result.hasWallet()) session.wallet = result.getWallet();
            plugin.progression.refreshPass(id);
            refresh(player);
            ui.say(player, "store.purchased", "product", quote.product().getDisplayName());
        }, error -> {
            Throwable cause = LobbyPlugin.cause(error);
            if (cause instanceof NexusRpcException rpc && StorePurchase.STALE_QUOTE.equals(rpc.getMessage())) {
                catalogs.invalidate("");
                ui.say(player, "store.offer-changed");
            } else if (definitive(error)) {
                plugin.error(player, error);
            } else {
                ui.say(player, "store.uncertain");
            }
        });
    }

    private static boolean definitive(Throwable error) {
        Throwable cause = LobbyPlugin.cause(error);
        return cause instanceof NexusRpcException rpc && switch (rpc.code()) {
            case "invalid_argument", "not_found", "permission_denied", "failed_precondition", "already_exists" -> true;
            default -> false;
        };
    }

    private void compare(Player player) {
        ui.load(player, "supporter-perks", () -> home(player), this::catalog, (screen, catalog) -> {
            var tiers = catalog.getProductsList().stream().filter(EconomyProduct::hasSupporter)
                .limit(LobbyUi.GRID.size()).toList();
            for (int i = 0; i < tiers.size(); i++) {
                EconomyProduct product = tiers.get(i);
                screen.tile("perk-" + product.getId(), LobbyUi.GRID.get(i), Material.NETHER_STAR,
                    ui.text(player, "store.product", "product", product.getDisplayName()), details(player, product, Map.of()),
                    () -> product(player, product, Map.of(), catalog.getCheckoutEnabled(), () -> compare(player)));
            }
            if (tiers.isEmpty()) screen.notice(Material.BARRIER, "store.empty");
        });
    }

    private List<Component> details(Player player, EconomyProduct product, Map<String, String> names) {
        var lines = new ArrayList<>(contents(player, product, names));
        for (EconomyCurrency currency : List.of(ECONOMY_CURRENCY_COINS, ECONOMY_CURRENCY_GEMS)) {
            long amount = StorePurchase.amount(product, currency);
            if (amount > 0) lines.add(virtualPrice(player, currency, amount));
        }
        if (product.getPrice().hasRealMoney()) lines.add(realPrice(player, product));
        return lines;
    }

    private List<Component> contents(Player player, EconomyProduct product, Map<String, String> names) {
        var lines = new ArrayList<Component>();
        if (!product.getDescription().isBlank()) lines.add(ui.text(player, "store.detail", "value", product.getDescription()));
        for (String item : product.getItemIdsList())
            lines.add(ui.text(player, "store.contains", "item", names.getOrDefault(item, LobbyUi.label(item))));
        if (product.getPackGems() > 0) lines.add(ui.text(player, "store.pack", "count", Long.toString(product.getPackGems())));
        if (!product.getSeasonId().isBlank()) lines.add(ui.text(player, "store.season", "season", LobbyUi.label(product.getSeasonId())));
        if (product.hasSupporter()) {
            SupporterPerks perks = product.getSupporter();
            lines.add(ui.text(player, "store.perk-name", "rank", perks.getDisplayName()));
            if (!perks.getPrefix().isBlank()) lines.add(plugin.api.messages().parse(perks.getPrefix()));
            if (!perks.getChatColor().isBlank()) lines.add(ui.text(player, "store.perk-color", "color", perks.getChatColor()));
            if (perks.getMonthlyGems() > 0) lines.add(ui.text(player, "store.perk-gems", "count", Long.toString(perks.getMonthlyGems())));
            if (perks.getQueuePriority()) lines.add(ui.text(player, priorityKey()));
            if (perks.getExtraPrivateGameSlots() > 0) lines.add(ui.text(player, "store.perk-games-pending", "count",
                Integer.toString(perks.getExtraPrivateGameSlots())));
            if (perks.getExtraSavedKitLayouts() > 0) lines.add(ui.text(player, "store.perk-layouts", "count",
                Integer.toString(perks.getExtraSavedKitLayouts())));
        }
        var requirements = product.getRequirements();
        if (!requirements.getSupporterRankId().isBlank()) lines.add(ui.text(player, "store.requires-rank",
            "rank", LobbyUi.label(requirements.getSupporterRankId())));
        for (String item : requirements.getOwnedItemIdsList())
            lines.add(ui.text(player, "store.requires-item", "item", names.getOrDefault(item, LobbyUi.label(item))));
        return lines;
    }

    private Component virtualPrice(Player player, EconomyCurrency currency, long value) {
        return ui.text(player, currency == ECONOMY_CURRENCY_COINS ? "store.coins" : "store.gem-price", "price", Long.toString(value));
    }

    private Component realPrice(Player player, EconomyProduct product) {
        String code = product.getPrice().getRealMoney().getCurrency().toUpperCase(Locale.ROOT);
        long amount = product.getPrice().getRealMoney().getAmountMinor();
        try {
            Currency currency = Currency.getInstance(code);
            String value = BigDecimal.valueOf(amount, Math.max(0, currency.getDefaultFractionDigits())).toPlainString();
            return ui.text(player, product.getPrice().getMonthlySubscription() ? "store.monthly" : "store.money",
                "price", value, "currency", code);
        } catch (IllegalArgumentException ignored) {
            return ui.text(player, "store.web-only");
        }
    }

    private static Material icon(EconomyProduct product) {
        return switch (product.getKind()) {
            case ECONOMY_PRODUCT_KIND_GEM_PACK -> Material.AMETHYST_SHARD;
            case ECONOMY_PRODUCT_KIND_SUPPORTER_RANK -> Material.NETHER_STAR;
            case ECONOMY_PRODUCT_KIND_BATTLE_PASS -> Material.WRITABLE_BOOK;
            case ECONOMY_PRODUCT_KIND_BUNDLE -> Material.BUNDLE;
            default -> Material.ARMOR_STAND;
        };
    }

    static String productUrl(String origin, String product) {
        if (!product.matches("[a-z0-9][a-z0-9_-]{0,63}")) return "";
        try {
            URI uri = URI.create(origin);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) return "";
            return uri.resolve("/store/product/" + product).toASCIIString();
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private java.util.concurrent.CompletableFuture<ListCatalogResponse> catalog() {
        return catalogs.get("", backend::catalog);
    }

    void refresh(Player player) {
        var session = plugin.players.session(player);
        if (session == null) return;
        int revision = ++session.economyRevision;
        String id = LobbyPlayers.id(player);
        plugin.receive(player, backend.wallet(id), wallet -> {
            if (revision == session.economyRevision) session.wallet = wallet;
        }, ignored -> {});
        plugin.receive(player, backend.entitlements(id), entitlements -> {
            if (revision == session.economyRevision) {
                session.entitlements = entitlements;
            }
        }, ignored -> {});
    }

    boolean priority(Player player) {
        var session = plugin.players.session(player);
        return session != null && activeSupporter(session.entitlements) && session.entitlements.getSupporter().getQueuePriority();
    }

    String priorityKey() {
        return "store.priority-pending";
    }

    static boolean activeSupporter(EconomyEntitlements entitlements) {
        if (entitlements == null || !entitlements.hasSupporter()) return false;
        if (!entitlements.hasSupporterExpiresAt()) return true;
        var expiry = entitlements.getSupporterExpiresAt();
        return java.time.Instant.now().isBefore(java.time.Instant.ofEpochSecond(expiry.getSeconds(), expiry.getNanos()));
    }

    Component walletLine(Player player) {
        var session = plugin.players.session(player);
        EconomyWallet wallet = session == null ? null : session.wallet;
        return wallet == null ? ui.text(player, "store.wallet-unavailable") : ui.text(player, "store.wallet",
            "coins", Long.toString(wallet.getCoins()), "gems", Long.toString(wallet.getGems()));
    }
}
