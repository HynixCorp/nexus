package us.jcedeno.nexus.uhc.combat;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Consumable;
import io.papermc.paper.datacomponent.item.consumable.ItemUseAnimation;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Skull;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import com.destroystokyo.paper.profile.PlayerProfile;
import us.jcedeno.nexus.game.participant.Participant;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.uhc.match.UhcMatch;

/** Drop or mark a player head and craft it into an apple with configurable healing. */
public final class GoldenHeads implements Listener, AutoCloseable {
    private final UhcMatch match;
    private final NamespacedKey key;

    /** Registers the head recipe for this plugin instance. */
    public GoldenHeads(UhcMatch match) {
        this.match = match;
        key = new NamespacedKey(match.plugin(), "golden_head");
        var recipe = new ShapedRecipe(key, goldenHead());
        recipe.shape("GGG", "GHG", "GGG");
        recipe.setIngredient('G', Material.GOLD_INGOT);
        recipe.setIngredient('H', Material.PLAYER_HEAD);
        Bukkit.addRecipe(recipe);
    }

    /** Adds a player head before scenario rewards and containers process the drops. */
    public void drop(Participant victim, PlayerProfile profile, Location location, java.util.List<ItemStack> drops) {
        if (!match.rules().enabled(HEADS) || match.scenarios().enabled("goldenretriever")
                || match.scenarios().enabled("barebones")) return;
        var base = location.getBlock();
        if (match.rules().enabled(HEAD_POLE) && !match.scenarios().enabled("timebomb")
                && base.getY() > location.getWorld().getMinHeight() && base.getY() < location.getWorld().getMaxHeight() - 1
                && base.isEmpty() && base.getRelative(0, 1, 0).isEmpty()
                && base.getRelative(0, -1, 0).getType().isSolid()) {
            var above = base.getRelative(0, 1, 0);
            base.setType(Material.OAK_FENCE, false);
            above.setType(Material.PLAYER_HEAD, false);
            if (above.getState() instanceof Skull skull) {
                skull.setProfile(io.papermc.paper.datacomponent.item.ResolvableProfile.resolvableProfile(profile));
                skull.update();
            }
            return;
        }
        drops.add(skull(victim, profile));
    }

    private ItemStack skull(Participant victim, PlayerProfile profile) {
        var head = ItemStack.of(Material.PLAYER_HEAD);
        head.editMeta(SkullMeta.class, meta -> {
            meta.setPlayerProfile(profile);
            meta.customName(match.text().get(Bukkit.getConsoleSender(), "combat.player-head", "player", victim.name()));
        });
        return head;
    }

    /** Creates a fresh head with the same metadata as the recipe result. */
    public ItemStack goldenHead() {
        var item = ItemStack.of(Material.GOLDEN_APPLE);
        item.editMeta(meta -> {
            meta.customName(match.text().get(Bukkit.getConsoleSender(), "combat.golden-head"));
            meta.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        });
        item.setData(DataComponentTypes.CONSUMABLE, Consumable.consumable().consumeSeconds(1.6f)
                .animation(ItemUseAnimation.EAT).sound(Key.key("minecraft", "entity.generic.eat")));
        return item;
    }

    @EventHandler
    public void craft(PrepareItemCraftEvent event) {
        if (event.getRecipe() instanceof ShapedRecipe recipe && recipe.getKey().equals(key)
                && (!(event.getView().getPlayer() instanceof Player player)
                || !match.playing(player) || !match.rules().enabled(HEADS))) {
            event.getInventory().setResult(null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        Player player = event.getPlayer();
        if (!match.playing(player)) return;
        var item = event.getItem();
        var type = item.getType();
        if (type != Material.GOLDEN_APPLE && type != Material.ENCHANTED_GOLDEN_APPLE) return;
        if (item.getPersistentDataContainer().has(key, PersistentDataType.BYTE)) {
            match.session().stat(player.getUniqueId(), "heads_eaten", 1);
            Bukkit.getScheduler().runTask(match.plugin(), () -> {
                if (!player.isDead() && match.playing(player)) {
                    player.setHealth(Math.min(PlayerSnapshot.maxHealth(player),
                            player.getHealth() + match.rules().number(HEAD_HEAL) * 2));
                    if (match.rules().enabled(ABSORPTION)) {
                        player.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, 2400, 0));
                    }
                }
            });
        } else {
            match.session().stat(player.getUniqueId(), "gapples_eaten", 1);
            match.session().stat(player.getUniqueId(), "golden_apples_eaten", 1);
            if (type == Material.ENCHANTED_GOLDEN_APPLE) {
                match.session().stat(player.getUniqueId(), "enchanted_gapples_eaten", 1);
            }
        }
    }

    @Override
    public void close() { Bukkit.removeRecipe(key); }
}
