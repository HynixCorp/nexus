package us.jcedeno.nexus.pillars;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.random.RandomGenerator;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;

final class ItemPool {
    private record Offer(Material type, int amount, int weight, PotionType potion) {
        ItemStack stack() {
            var stack = ItemStack.of(type, amount);
            if (potion != null) stack.editMeta(PotionMeta.class, meta -> meta.setBasePotionType(potion));
            return stack;
        }
    }

    private record Table(List<Offer> offers, int total) {
        Table(List<Offer> offers) {
            this(List.copyOf(offers), offers.stream().mapToInt(Offer::weight).reduce(0, Math::addExact));
            if (total <= 0) throw new IllegalArgumentException("Empty Pillars drop table");
        }

        ItemStack draw(RandomGenerator random) {
            int ticket = random.nextInt(total);
            for (Offer offer : offers) {
                if (ticket < offer.weight()) return offer.stack();
                ticket -= offer.weight();
            }
            throw new IllegalStateException("Invalid drop weights");
        }
    }

    private final Table all;
    private final Table blocks;

    ItemPool(ConfigurationSection section) {
        var offers = new ArrayList<Offer>();
        for (String key : section.getKeys(false)) {
            var row = Objects.requireNonNull(section.getConfigurationSection(key), key);
            var type = Material.matchMaterial(key);
            int amount = row.getInt("amount", 1);
            int weight = row.getInt("weight");
            if (type == null || !type.isItem() || type.isAir() || amount < 1 || amount > type.getMaxStackSize() || weight < 1)
                throw new IllegalArgumentException("Invalid Pillars drop: " + key);
            var potion = row.isString("potion") ? PotionType.valueOf(row.getString("potion").toUpperCase(Locale.ROOT)) : null;
            if (potion != null && !(ItemStack.of(type).getItemMeta() instanceof PotionMeta))
                throw new IllegalArgumentException("Expected a potion item: " + key);
            offers.add(new Offer(type, amount, weight, potion));
        }
        all = new Table(offers);
        blocks = new Table(offers.stream().filter(o -> o.type().isBlock()).toList());
    }

    ItemStack draw(RandomGenerator random, boolean onlyBlocks) {
        return (onlyBlocks ? blocks : all).draw(random);
    }
}
