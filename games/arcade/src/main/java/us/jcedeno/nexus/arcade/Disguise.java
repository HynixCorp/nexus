package us.jcedeno.nexus.arcade;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.BoundingBox;

/** Positions a visible prop and keeps its hit volume aligned with the rendered model. */
final class Disguise {
    record Prop(Material material, boolean block) {
        Display spawn(ArcadeArena arena, Location feet) {
            if (block) {
                return arena.spawn(render(feet), BlockDisplay.class, display -> display.setBlock(material.createBlockData()));
            }
            return arena.spawn(render(feet), ItemDisplay.class, display -> {
                display.setItemStack(ItemStack.of(material));
                display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            });
        }

        Location render(Location feet) {
            var base = new Location(feet.getWorld(), feet.getX(), feet.getY(), feet.getZ());
            return block ? base.add(-0.5, 0, -0.5) : base.add(0, 0.35, 0);
        }

        BoundingBox bounds(Location feet) {
            double width = block ? 0.5 : 0.35;
            return BoundingBox.of(feet.clone().add(-width, 0, -width),
                feet.clone().add(width, block ? 1 : 0.75, width));
        }
    }

    final Prop prop;
    final Display display;
    private Location locked;
    private Location feet;

    Disguise(Prop prop, ArcadeArena arena, Location start) {
        this.prop = prop;
        feet = start.clone();
        display = prop.spawn(arena, feet);
        display.setTeleportDuration(2);
    }

    static Location snap(Location feet) {
        return new Location(feet.getWorld(), feet.getBlockX() + 0.5, feet.getBlockY(), feet.getBlockZ() + 0.5,
            feet.getYaw(), feet.getPitch());
    }

    boolean locked() {
        return locked != null;
    }

    void lock(Location at) {
        locked = at.clone();
        follow(at);
    }

    void unlock() {
        locked = null;
    }

    Location location(Location playerFeet) {
        return (locked == null ? playerFeet : locked).clone();
    }

    void follow(Location playerFeet) {
        Location at = location(playerFeet);
        if (!at.toVector().equals(feet.toVector())) {
            feet = at;
            display.teleport(prop.render(feet));
        }
    }

    BoundingBox bounds() {
        return prop.bounds(feet);
    }
}
