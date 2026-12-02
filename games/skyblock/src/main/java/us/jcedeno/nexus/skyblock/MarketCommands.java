package us.jcedeno.nexus.skyblock;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.ItemStack;

final class MarketCommands {
    private final SkyBlockRealm realm;

    MarketCommands(SkyBlockRealm realm) {
        this.realm = realm;
    }

    void run(Player player, String[] args) {
        UUID id = player.getUniqueId();
        switch (args[0]) {
            case "balance" -> realm.send(player, "balance", SkyBlockRealm.value("coins", realm.state.balance(id)));
            case "claim" -> claim(player);
            case "shop" -> shop(player, args);
            case "auction" -> auction(player, args);
            default -> throw new IllegalArgumentException();
        }
    }

    private void claim(Player player) {
        UUID id = player.getUniqueId();
        var deliveries = realm.state.mail.get(id);
        if (deliveries == null || deliveries.isEmpty()) {
            realm.send(player, "mail-empty");
            return;
        }
        if (!freeHands(player)) return;
        var item = MarketItems.decode(deliveries.getFirst());
        var contents = realm.items.insert(player, item);
        if (contents == null) {
            realm.send(player, "inventory-full");
            return;
        }
        var receipt = realm.items.stage(realm.state, player, contents);
        deliveries.removeFirst();
        if (deliveries.isEmpty()) realm.state.mail.remove(id);
        realm.changed(() -> {
            realm.recoverMarket(id, receipt);
            int left = realm.state.mail.getOrDefault(id, java.util.List.of()).size();
            realm.send(player, "mail-claimed", SkyBlockRealm.value("item", item.getType().name()),
                SkyBlockRealm.value("amount", item.getAmount()), SkyBlockRealm.value("left", left));
        });
    }

    private void shop(Player player, String[] args) {
        UUID id = player.getUniqueId();
        if (args.length == 1) {
            realm.send(player, "shop-prices", SkyBlockRealm.value("buy", prices(realm.config.buy())),
                SkyBlockRealm.value("sell", prices(realm.config.sell())));
            return;
        }
        switch (args[1]) {
            case "buy" -> {
                require(args, 4);
                Material material = Material.matchMaterial(args[2]);
                Integer price = material == null ? null : realm.config.buy().get(material);
                int count = count(args[3]);
                if (price == null || count > material.getMaxStackSize()) throw new IllegalArgumentException();
                long coins = (long) price * count;
                String item = MarketItems.encode(ItemStack.of(material, count));
                if (!realm.state.debit(id, coins)) {
                    realm.send(player, "funds");
                    return;
                }
                realm.state.deliver(id, item);
                realm.audit("shop_buy", id, 0, coins);
                realm.changed(() -> realm.send(player, "shop-bought", SkyBlockRealm.value("coins", coins)));
            }
            case "sell" -> {
                require(args, 3);
                if (!freeHands(player)) return;
                var held = player.getInventory().getItemInMainHand();
                Integer price = realm.config.sell().get(held.getType());
                int count = count(args[2]);
                if (price == null || !held.isSimilar(ItemStack.of(held.getType()))) {
                    realm.send(player, "shop-unlisted");
                    return;
                }
                var contents = realm.items.extract(player, count);
                if (contents == null) {
                    realm.send(player, "hold-stack");
                    return;
                }
                var receipt = realm.items.stage(realm.state, player, contents);
                long coins = (long) price * count;
                realm.state.credit(id, coins);
                realm.audit("shop_sell", id, 0, coins);
                realm.changed(() -> {
                    realm.recoverMarket(id, receipt);
                    realm.send(player, "shop-sold", SkyBlockRealm.value("coins", coins));
                });
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private void auction(Player player, String[] args) {
        UUID id = player.getUniqueId();
        if (args.length == 1 || args[1].equals("list")) {
            if (realm.state.listings.isEmpty()) {
                realm.send(player, "auction-empty");
                return;
            }
            int page = args.length > 2 ? Integer.parseInt(args[2]) : 1;
            if (page < 1 || page > 100_000) throw new IllegalArgumentException();
            realm.send(player, "auction-page", SkyBlockRealm.value("page", page));
            realm.state.listings.values().stream().skip((long) (page - 1) * 8).limit(8).forEach(listing -> {
                var item = MarketItems.decode(listing.item());
                realm.send(player, "auction-row", SkyBlockRealm.value("id", listing.id()),
                    SkyBlockRealm.value("amount", listing.amount()),
                    Placeholder.component("item", item.effectiveName().hoverEvent(item.asHoverEvent())),
                    SkyBlockRealm.value("coins", listing.price()));
            });
            return;
        }
        switch (args[1]) {
            case "sell" -> {
                require(args, 4);
                if (!freeHands(player)) return;
                long coins = Long.parseLong(args[3]);
                int count = count(args[2]);
                var held = player.getInventory().getItemInMainHand();
                var contents = realm.items.extract(player, count);
                if (contents == null || realm.trials.bound(held)) {
                    realm.send(player, "hold-stack");
                    return;
                }
                if (coins < 1 || coins > realm.config.maxPrice()) throw new IllegalArgumentException();
                String payload = MarketItems.encode(held.asQuantity(count));
                if (realm.state.listings.values().stream()
                    .filter(listing -> listing.seller().equals(id)).count() >= realm.config.maxListings()) {
                    realm.send(player, "auction-limit");
                    return;
                }
                var receipt = realm.items.stage(realm.state, player, contents);
                var listing = realm.state.offer(id, coins, count, payload, realm.config.maxListings());
                realm.audit("auction_list", id, listing.id(), coins);
                realm.changed(() -> {
                    realm.recoverMarket(id, receipt);
                    realm.send(player, "auction-listed", SkyBlockRealm.value("id", listing.id()));
                });
            }
            case "buy" -> {
                require(args, 4);
                if (!realm.state.purchase(id, Long.parseLong(args[2]), Long.parseLong(args[3]),
                    SkyBlockRealm.now(), realm.config.logEntries())) {
                    realm.send(player, "auction-unavailable");
                    return;
                }
                realm.changed(() -> realm.send(player, "auction-bought"));
            }
            case "cancel" -> {
                require(args, 3);
                if (!realm.state.cancel(id, Long.parseLong(args[2]), SkyBlockRealm.now(), realm.config.logEntries())) {
                    realm.send(player, "auction-unavailable");
                    return;
                }
                realm.changed(() -> realm.send(player, "auction-cancelled"));
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private boolean freeHands(Player player) {
        var top = player.getOpenInventory().getTopInventory();
        if (top.getType() == InventoryType.CRAFTING && top instanceof org.bukkit.inventory.CraftingInventory crafting
            && player.getItemOnCursor().getType().isAir()
            && Arrays.stream(crafting.getMatrix()).allMatch(item -> item == null || item.isEmpty())) return true;
        realm.send(player, "close-inventory");
        return false;
    }

    private static int count(String value) {
        int count = Integer.parseInt(value);
        if (count < 1 || count > 99) throw new IllegalArgumentException();
        return count;
    }

    private static String prices(Map<Material, Integer> values) {
        return String.join(", ", values.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(entry -> entry.getKey() + " " + entry.getValue()).toList());
    }

    static void require(String[] args, int length) {
        if (args.length != length) throw new IllegalArgumentException(Arrays.toString(args));
    }
}
