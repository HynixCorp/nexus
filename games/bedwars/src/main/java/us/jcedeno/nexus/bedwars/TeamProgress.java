package us.jcedeno.nexus.bedwars;

import static us.jcedeno.nexus.bedwars.ShopCatalog.*;

import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.List;
import java.util.function.IntFunction;

/** Upgrade levels and FIFO trap queue owned by one team. */
final class TeamProgress {
    private final EnumMap<Upgrade, Integer> levels = new EnumMap<>(Upgrade.class);
    private final ArrayDeque<Trap> queue = new ArrayDeque<>();

    int level(Upgrade upgrade) { return levels.getOrDefault(upgrade, 0); }
    List<Trap> traps() { return List.copyOf(queue); }

    ShopTransaction.Result upgrade(Upgrade upgrade, UpgradeOffer offer, BedWarsSettings.Mode mode,
                                    IntFunction<ShopTransaction.Result> pay) {
        int price = offer.price(mode, level(upgrade));
        if (price == 0) return ShopTransaction.Result.MAXED;
        var result = pay.apply(price);
        if (result == ShopTransaction.Result.OK) levels.merge(upgrade, 1, Integer::sum);
        return result;
    }

    ShopTransaction.Result enqueue(Trap trap, int capacity, ShopCatalog catalog, IntFunction<ShopTransaction.Result> pay) {
        if (queue.size() >= capacity) return ShopTransaction.Result.QUEUE_FULL;
        var result = pay.apply(catalog.trapPrice(queue.size()));
        if (result == ShopTransaction.Result.OK) queue.addLast(trap);
        return result;
    }

    Trap trigger(boolean milk) { return milk ? null : queue.pollFirst(); }
}
