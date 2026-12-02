package us.jcedeno.nexus.bedwars;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static us.jcedeno.nexus.bedwars.BedWarsMatch.number;
import static us.jcedeno.nexus.bedwars.ShopCatalog.*;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.ListValue;
import com.google.protobuf.Value;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.item.ItemBuilder;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;

/** Chest views and transactional handling for the item and team shops. */
final class BedWarsShops {
    private final BedWarsMatch match;
    final ShopCatalog catalog;
    private static final int MAX_QUICK_BUY = 45;

    private final Map<UUID, List<String>> quickBuy = new HashMap<>();
    private final Set<UUID> edited = new HashSet<>();
    private PaperPreferences.Watch watch;

    BedWarsShops(BedWarsMatch match, ShopCatalog catalog) {
        this.match = match;
        this.catalog = catalog;
    }

    void bind(PaperPreferences preferences) {
        if (preferences != null) {
            watch = preferences.watch(match.plugin, "bedwars.quickbuy", this::loaded, (player, failure) -> {});
        }
    }

    private void loaded(Player player, ListPreferencesResponse state) {
        var id = player.getUniqueId();
        if (edited.contains(id)) return;
        var saved = state.getDocumentsList().stream().filter(doc -> doc.getSlot() == 0).findFirst();
        quickBuy.put(id, saved.map(doc -> decode(doc.getData())).orElse(catalog.quickBuy));
    }

    private List<String> decode(ByteString data) {
        if (data.size() > 16 * 1024) return catalog.quickBuy;
        try {
            return ListValue.parseFrom(data).getValuesList().stream()
                .filter(value -> value.hasStringValue()).map(Value::getStringValue)
                .filter(id -> catalog.find(id) != null).distinct().limit(MAX_QUICK_BUY).toList();
        } catch (InvalidProtocolBufferException malformed) {
            return catalog.quickBuy;
        }
    }

    void open(Player player, boolean upgrades) {
        if (upgrades) openUpgrades(player);
        else openItems(player, null, false);
    }

    List<String> quick(Player player) {
        return quickBuy.getOrDefault(player.getUniqueId(), catalog.quickBuy);
    }

    private boolean ready(Player player) {
        return watch == null || watch.snapshot(player).isPresent();
    }

    CompletableFuture<?> toggleQuickBuy(Player player, String offerId) {
        var selection = new ArrayList<>(quick(player));
        if (!selection.remove(offerId)) {
            if (selection.size() >= MAX_QUICK_BUY) return CompletableFuture.completedFuture(null);
            selection.add(offerId);
        }
        var id = player.getUniqueId();
        var updated = List.copyOf(selection);
        edited.add(id);
        quickBuy.put(id, updated);
        if (watch == null) return CompletableFuture.completedFuture(null);
        var encoded = ListValue.newBuilder();
        selection.forEach(offer -> encoded.addValues(Value.newBuilder().setStringValue(offer)));
        var receipt = watch.save(player, 0, encoded.build().toByteString());
        Schedulers.onMain(match.plugin, receipt, (saved, failure) -> {
            if (failure != null && player.isOnline() && quickBuy.get(id) == updated) {
                match.tell(player, "shop.quick-unsaved");
            }
        });
        return receipt;
    }

    private void openItems(Player player, Category category, boolean editing) {
        String title = editing ? "shop.edit-title" : category == null ? "shop.title" : "shop." + key(category);
        match.api.menus().open(player, new Menu(match.text(player, title), 6) {
            @Override protected void render(MenuView view) {
                var team = match.team(player);
                button(view, 0, Material.NETHER_STAR, "shop.quick", () -> openItems(player, null, editing));
                var materials = List.of(Material.WHITE_WOOL, Material.IRON_SWORD, Material.IRON_PICKAXE, Material.POTION, Material.TNT);
                for (var option : Category.values())
                    button(view, option.ordinal() + 1, materials.get(option.ordinal()), "shop." + key(option),
                        () -> openItems(player, option, editing));
                button(view, 8, editing ? Material.LIME_DYE : Material.WRITABLE_BOOK, editing ? "shop.done" : "shop.edit",
                    () -> {
                        if (!editing && !ready(player)) match.tell(player, "shop.quick-unavailable");
                        else openItems(player, category, !editing);
                    });
                var selected = quick(player);
                var offers = category == null ? selected.stream().map(catalog::find).toList() : catalog.category(category);
                int slot = 9;
                var mutator = match.settings.mutator();
                for (var offer : offers) {
                    if (!offer.matches(mutator) || (!editing && !offer.available(mutator, match.time() / 20))) continue;
                    var icon = match.gear.item(offer, team.base.colour());
                    decorate(player, icon, offer.kind() == Kind.TEAM_WOOL ? "item.wool" : "item." + offer.id(),
                        offer.currency(), offer.price(), offer.amount(), editing && selected.contains(offer.id()));
                    view.set(slot++, icon, click -> {
                        if (!match.nearShop(player, team, false)) return;
                        if (editing) {
                            if (!ready(player)) match.tell(player, "shop.quick-unavailable");
                            else toggleQuickBuy(player, offer.id());
                        } else {
                            var result = purchase(player, team, offer);
                            feedback(player, result, "item." + offer.id());
                        }
                        view.refresh();
                    });
                }
            }

            @Override public long refreshTicks() { return 20; }
        });
    }

    ShopTransaction.Result purchase(Player player, BedWarsTeam team, Offer offer) {
        if (!offer.available(match.settings.mutator(), match.time() / 20)) return ShopTransaction.Result.LOCKED;
        var life = match.life(player);
        var type = offer.kind();
        int current = life.loadout.tier(type);
        switch (type) {
            case AXE, PICKAXE -> {
                if (offer.tier() <= current) return ShopTransaction.Result.MAXED;
                if (offer.tier() != current + 1) return ShopTransaction.Result.LOCKED;
            }
            case ARMOUR -> { if (offer.tier() <= current) return ShopTransaction.Result.MAXED; }
            case SHEARS -> { if (current > 0) return ShopTransaction.Result.MAXED; }
            default -> { }
        }
        ItemStack reward = type == Kind.ARMOUR ? null : match.gear.item(offer, team.base.colour());
        var result = ShopTransaction.purchase(player.getInventory(), offer.currency().material, offer.price(), reward,
            type == Kind.PICKAXE || type == Kind.AXE || type == Kind.SWORD ? item -> match.gear.is(item, type) : null);
        if (result == ShopTransaction.Result.OK) {
            life.loadout.equip(offer);
            if (type == Kind.ARMOUR) match.gear.armour(player, life.loadout, team.base.colour(), team.progress.level(Upgrade.REINFORCED));
            match.gear.sharpen(player, team.progress);
        }
        return result;
    }

    private void openUpgrades(Player player) {
        match.api.menus().open(player, new Menu(match.text(player, "upgrades.title"), 3) {
            @Override protected void render(MenuView view) {
                var team = match.team(player);
                for (var upgrade : Upgrade.values()) {
                    var offer = catalog.upgrades.get(upgrade);
                    String path = "upgrades." + key(upgrade);
                    var icon = ItemStack.of(offer.icon());
                    decorate(player, icon, path, Currency.DIAMONDS, offer.price(match.settings.mode(), team.progress.level(upgrade)), 1, false);
                    view.set(upgrade.ordinal(), icon, click -> {
                        if (!match.nearShop(player, team, true)) return;
                        var result = team.progress.upgrade(upgrade, offer, match.settings.mode(), price -> pay(player, price));
                        if (result == ShopTransaction.Result.OK) applied(team, upgrade);
                        feedback(player, result, path);
                        view.refresh();
                    });
                }
                for (var trap : Trap.values()) {
                    String path = "traps." + key(trap);
                    var icon = ItemStack.of(catalog.traps.get(trap).icon());
                    decorate(player, icon, path, Currency.DIAMONDS, catalog.trapPrice(team.progress.traps().size()), 1, false);
                    view.set(9 + trap.ordinal(), icon, click -> {
                        if (!match.nearShop(player, team, true)) return;
                        var result = team.progress.enqueue(trap, match.settings.trapQueue(), catalog, price -> pay(player, price));
                        feedback(player, result, path);
                        view.refresh();
                    });
                }
                for (int index = 0; index < match.settings.trapQueue(); index++) {
                    var queue = team.progress.traps();
                    if (index < queue.size()) {
                        Trap trap = queue.get(index);
                        button(view, 18 + index, catalog.traps.get(trap).icon(), "traps." + key(trap), () -> {});
                    } else button(view, 18 + index, Material.GRAY_STAINED_GLASS_PANE, "traps.empty", () -> {});
                }
            }

            @Override public long refreshTicks() { return 20; }
        });
    }

    private void applied(BedWarsTeam team, Upgrade upgraded) {
        for (UUID id : team.roster.members()) {
            Player player = match.plugin.getServer().getPlayer(id);
            if (player == null || !match.fighter(player)) continue;
            if (upgraded == Upgrade.REINFORCED)
                match.gear.armour(player, match.life(player).loadout, team.base.colour(), team.progress.level(upgraded));
            if (upgraded == Upgrade.SHARPENED) match.gear.sharpen(player, team.progress);
            match.refreshUpgrades(player);
        }
    }

    private static ShopTransaction.Result pay(Player player, int price) {
        return ShopTransaction.purchase(player.getInventory(), Material.DIAMOND, price, null, null);
    }

    private void button(MenuView view, int slot, Material material, String label, Runnable action) {
        view.set(slot, ItemBuilder.of(material).name(match.text(view.viewer(), label)).build(), click -> action.run());
    }

    private void decorate(Player player, ItemStack icon, String label, Currency currency, int price, int amount, boolean pinned) {
        icon.editMeta(meta -> {
            meta.displayName(match.text(player, label));
            var lore = new ArrayList<net.kyori.adventure.text.Component>();
            if (price > 0) lore.add(match.text(player, "shop.price", number("price", price),
                component("currency", match.text(player, "currency." + currency.id()))));
            else lore.add(match.text(player, "purchase.maxed"));
            if (amount > 1) lore.add(match.text(player, "shop.amount", number("amount", amount)));
            if (pinned) lore.add(match.text(player, "shop.pinned"));
            meta.lore(lore);
        });
    }

    private void feedback(Player player, ShopTransaction.Result result, String item) {
        match.tell(player, "purchase." + key(result), component("item", match.text(player, item)));
        player.playSound(player, result == ShopTransaction.Result.OK ? org.bukkit.Sound.ENTITY_EXPERIENCE_ORB_PICKUP
            : org.bukkit.Sound.BLOCK_NOTE_BLOCK_BASS, 0.5f, 1.2f);
    }
}
