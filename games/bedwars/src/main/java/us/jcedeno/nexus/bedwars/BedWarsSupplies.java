package us.jcedeno.nexus.bedwars;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.entity.Item;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/** Production clocks and their physical pickups and floating displays. */
final class BedWarsSupplies {
    private record Source(ShopCatalog.Currency currency, BedWarsSettings.Supply supply,
                          GeneratorClock clock, List<Item> drops) {
        Source(ShopCatalog.Currency currency, BedWarsSettings.Supply supply) {
            this(currency, supply, new GeneratorClock(supply), new ArrayList<>());
        }
    }

    private record Generator(ArenaPlan.Point pad, Location location, BedWarsTeam owner, List<Source> sources, TextDisplay display) {}

    private final List<Generator> generators = new ArrayList<>();
    private final Map<ArenaPlan.Point, Generator> pads = new HashMap<>();
    private final Map<ArenaPlan.Point, BedWarsTeam> terminals = new HashMap<>();
    private final Map<ArenaPlan.Point, Integer> publicLevels = new HashMap<>();
    private final Map<ArenaPlan.Point, TextDisplay> terminalLabels = new HashMap<>();
    private final NamespacedKey resource;
    private final BedWarsMatch match;

    BedWarsSupplies(Plugin plugin, BedWarsMatch match) {
        resource = new NamespacedKey(plugin, "generated_resource");
        this.match = match;
    }

    void start() {
        var settings = match.settings;
        for (var team : match.teams()) {
            if (settings.mode().eggWars()) {
                var point = team.base.crafter();
                terminals.put(point, team);
                var label = display(match.arena.at(point).add(0, 1.5, 0));
                label.text(match.text(null, "eggwars.terminal", BedWarsMatch.number("price", settings.eggs().autoForgePrice())));
                terminalLabels.put(point, label);
            }
            add(match.arena.at(team.base.forge()), team,
                new Source(ShopCatalog.Currency.IRON, settings.iron()),
                new Source(ShopCatalog.Currency.GOLD, settings.gold()),
                new Source(ShopCatalog.Currency.EMERALDS, settings.forgeEmerald()));
        }
        for (var point : match.arena.plan().diamond) add(match.arena.at(point), null,
            new Source(ShopCatalog.Currency.DIAMONDS, settings.diamond()));
        for (var point : match.arena.plan().emerald) add(match.arena.at(point), null,
            new Source(ShopCatalog.Currency.EMERALDS, settings.emerald()));
    }

    private static TextDisplay display(Location location) {
        return location.getWorld().spawn(location, TextDisplay.class, entity -> {
            entity.setBillboard(TextDisplay.Billboard.CENTER);
            entity.setShadowed(true);
            entity.setSeeThrough(false);
            entity.setPersistent(false);
        });
    }

    private void add(Location location, BedWarsTeam owner, Source... sources) {
        var display = display(location.clone().add(0, 2.4, 0));
        var pad = new ArenaPlan.Point(location.getBlockX(), location.getBlockY() - 1, location.getBlockZ());
        var generator = new Generator(pad, location, owner, List.of(sources), display);
        generators.add(generator);
        if (match.settings.mode().eggWars()) pads.put(pad, generator);
    }

    boolean station(Block block) {
        var point = BedWarsArena.point(block);
        return pads.containsKey(point) || terminals.containsKey(point);
    }

    void upgrade(Player player, Block block) {
        var point = BedWarsArena.point(block);
        var home = match.team(player);
        var terminal = terminals.get(point);
        ShopTransaction.Result result;
        if (terminal != null) {
            if (terminal != home) return;
            result = pay(player, match.settings.eggs().autoForgePrice());
            if (result == ShopTransaction.Result.OK) {
                block.setType(Material.CRAFTER, false);
                terminals.remove(point);
                terminalLabels.remove(point).remove();
            }
        } else {
            var generator = pads.get(point);
            if (generator == null) return;
            if (generator.owner != null) {
                if (generator.owner != home) return;
                var forge = ShopCatalog.Upgrade.FORGE;
                result = home.progress.upgrade(forge, match.shops.catalog.upgrades.get(forge),
                    match.settings.mode(), price -> pay(player, price));
            } else {
                var prices = match.settings.eggs().publicPrices();
                int level = publicLevels.getOrDefault(generator.pad, 0);
                result = level == prices.size() ? ShopTransaction.Result.MAXED : pay(player, prices.get(level));
                if (result == ShopTransaction.Result.OK) publicLevels.put(point, level + 1);
            }
        }
        match.tell(player, "purchase." + ShopCatalog.key(result),
            Placeholder.component("item", match.text(player, terminal != null ? "eggwars.auto-forge" : "eggwars.generator")));
    }

    private static ShopTransaction.Result pay(Player player, int diamonds) {
        return ShopTransaction.purchase(player.getInventory(), Material.DIAMOND, diamonds, null, null);
    }

    void tick(long tick) {
        for (var generator : generators) {
            int forgeLevel = generator.owner == null ? publicLevels.getOrDefault(generator.pad, 0) : generator.owner.progress.level(ShopCatalog.Upgrade.FORGE);
            Source first = generator.sources.getFirst();
            for (var source : generator.sources) {
                if (!source.clock.advance(tick, forgeLevel)) continue;
                source.drops.removeIf(item -> !item.isValid());
                if (source.drops.size() < source.supply.cap()) {
                    Item item = generator.location.getWorld().dropItem(generator.location, ItemStack.of(source.currency.material),
                        entity -> entity.getPersistentDataContainer().set(resource, PersistentDataType.STRING, source.currency.id()));
                    source.drops.add(item);
                }
            }
            if (tick % 20 == 0 || tick == 1) {
                String name = generator.owner == null ? first.currency.id() : "forge";
                var label = match.text(null, "generator." + name,
                    Placeholder.unparsed("tier", Integer.toString(first.clock.tier())),
                    Placeholder.unparsed("seconds", Long.toString(first.clock.seconds(tick))));
                if (match.settings.mode().eggWars()) {
                    var prices = match.settings.eggs().publicPrices();
                    int price;
                    if (generator.owner != null)
                        price = match.shops.catalog.upgrades.get(ShopCatalog.Upgrade.FORGE).price(match.settings.mode(), forgeLevel);
                    else price = forgeLevel < prices.size() ? prices.get(forgeLevel) : 0;
                    if (price > 0) label = label.appendNewline().append(match.text(null, "eggwars.price", BedWarsMatch.number("price", price)));
                }
                generator.display.text(label);
            }
        }
    }

    String tracked(Item item) { return item.getPersistentDataContainer().get(resource, PersistentDataType.STRING); }

    void collect(Item item, java.util.UUID player, int count) {
        String kind = tracked(item);
        if (kind == null || count <= 0) return;
        match.session.stat(player, "resources_collected", count);
        match.session.stat(player, kind.toLowerCase(Locale.ROOT) + "_collected", count);
    }

    void close() {
        for (var generator : generators) {
            generator.display.remove();
            for (var source : generator.sources) source.drops.forEach(Item::remove);
        }
        generators.clear();
        pads.clear();
        terminals.clear();
        publicLevels.clear();
        terminalLabels.values().forEach(TextDisplay::remove);
        terminalLabels.clear();
    }
}
