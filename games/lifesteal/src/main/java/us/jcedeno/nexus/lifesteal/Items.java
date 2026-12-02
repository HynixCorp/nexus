package us.jcedeno.nexus.lifesteal;

import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;

final class Items implements Listener {
    private final LifestealPlugin game;
    private final NamespacedKey marker;
    Items(LifestealPlugin game) {
        this.game = game;
        marker = new NamespacedKey(game, "item");
        for (String id : List.of("heart", "revive")) {
            var cfg = Objects.requireNonNull(game.getConfig().getConfigurationSection("recipes." + id));
            var result = new ItemStack(Material.valueOf(cfg.getString("material")));
            result.editMeta(meta -> {
                meta.itemName(game.text(Bukkit.getConsoleSender(), id.equals("heart") ? "heart" : "revive-item"));
                meta.getPersistentDataContainer().set(marker, PersistentDataType.STRING, id);
            });
            var key = new NamespacedKey(game, id);
            var recipe = new ShapedRecipe(key, result);
            recipe.shape(cfg.getStringList("shape").toArray(String[]::new));
            var ingredients = Objects.requireNonNull(cfg.getConfigurationSection("ingredients"));
            ingredients.getKeys(false).forEach(k -> recipe.setIngredient(k.charAt(0), Material.valueOf(ingredients.getString(k))));
            Bukkit.removeRecipe(key);
            Bukkit.addRecipe(recipe);
        }
    }
    boolean marked(ItemStack item, String id) {
        return item != null && id.equals(item.getPersistentDataContainer().get(marker, PersistentDataType.STRING));
    }
    @EventHandler public void interact(PlayerInteractEvent event) {
        if (!event.getAction().isRightClick() || !marked(event.getItem(), "heart")) return;
        event.setCancelled(true);
        Player p = event.getPlayer();
        if (game.escrow.locked(p) || !game.playing(p)) return;
        if (!game.season.gain(p.getUniqueId(), game.cap)) { game.tell(p, "cap"); return; }
        p.getInventory().setItem(Objects.requireNonNull(event.getHand()), event.getItem().subtract());
        game.apply(p);
        game.tell(p, "gain", LifestealPlugin.arg("n", game.member(p).hearts));
        game.save();
        us.jcedeno.nexus.core.NexusApi.get().cosmetics().objective(p, p.getLocation(), "heart");
    }
}
