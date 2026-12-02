package us.jcedeno.nexus.murdermystery;

import java.util.ArrayDeque;
import java.util.List;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Display-only pickups, thrown knives, and silhouettes at the spot of a loss. */
final class MansionProps {
    private static final int MAX_CORPSES = 32;
    private final ArrayDeque<List<Entity>> corpses = new ArrayDeque<>();

    ItemDisplay display(Location at, ItemStack item, float scale, boolean glow) {
        return spawn(at, item, scale, 0, glow, false);
    }

    ItemDisplay knife(Location at, ItemStack item) {
        return spawn(at, item, 0.8f, (float) Math.PI / 2, false, true);
    }

    private ItemDisplay spawn(Location at, ItemStack item, float scale, float angle, boolean glow, boolean moving) {
        return at.getWorld().spawn(at, ItemDisplay.class, display -> {
            display.setItemStack(item);
            display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            display.setTransformation(new Transformation(new Vector3f(), new Quaternionf().rotateZ(angle),
                new Vector3f(scale), new Quaternionf()));
            display.setBillboard(Display.Billboard.FIXED);
            display.setGlowing(glow);
            display.setPersistent(false);
            if (moving) {
                display.setTeleportDuration(1);
            }
        });
    }

    void corpse(Player player, Location at) {
        var head = new ItemStack(Material.PLAYER_HEAD);
        head.editMeta(SkullMeta.class, meta -> meta.setPlayerProfile(player.getPlayerProfile()));
        var feet = at.clone();
        feet.setPitch(0);
        var back = feet.getDirection().multiply(-0.65);
        var body = spawn(feet.clone().add(0, 0.22, 0), new ItemStack(Material.LEATHER_CHESTPLATE),
            0.8f, 0, false, false);
        body.setTransformation(new Transformation(new Vector3f(), new Quaternionf().rotateX((float) Math.PI / 2),
            new Vector3f(0.85f), new Quaternionf()));
        var skull = spawn(feet.add(back).add(0, 0.20, 0), head, 0.55f, 0, false, false);
        if (corpses.size() == MAX_CORPSES) {
            corpses.removeFirst().forEach(Entity::remove);
        }
        corpses.add(List.of(body, skull));
    }

    void clearCorpses() {
        corpses.forEach(corpse -> corpse.forEach(Entity::remove));
        corpses.clear();
    }
}
