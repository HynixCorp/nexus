package us.jcedeno.nexus.bedwars;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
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

    private record Generator(Location location, BedWarsTeam owner, List<Source> sources, TextDisplay display) {}

    private final List<Generator> generators = new ArrayList<>();
    private final NamespacedKey resource;
    private final BedWarsMatch match;

    BedWarsSupplies(Plugin plugin, BedWarsMatch match) {
        resource = new NamespacedKey(plugin, "generated_resource");
        this.match = match;
    }

    void start() {
        var settings = match.settings;
        for (var team : match.teams()) {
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

    private void add(Location location, BedWarsTeam owner, Source... sources) {
        var display = location.getWorld().spawn(location.clone().add(0, 2.4, 0), TextDisplay.class, entity -> {
            entity.setBillboard(TextDisplay.Billboard.CENTER);
            entity.setShadowed(true);
            entity.setSeeThrough(false);
            entity.setPersistent(false);
        });
        generators.add(new Generator(location, owner, List.of(sources), display));
    }

    void tick(long tick) {
        for (var generator : generators) {
            int forgeLevel = generator.owner == null ? 0 : generator.owner.progress.level(ShopCatalog.Upgrade.FORGE);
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
                generator.display.text(match.text(null, "generator." + name,
                    Placeholder.unparsed("tier", Integer.toString(first.clock.tier())),
                    Placeholder.unparsed("seconds", Long.toString(first.clock.seconds(tick)))));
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
    }
}
