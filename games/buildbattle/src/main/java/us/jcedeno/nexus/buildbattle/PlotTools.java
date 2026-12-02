package us.jcedeno.nexus.buildbattle;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static us.jcedeno.nexus.buildbattle.BuildText.number;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import org.bukkit.DyeColor;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.WeatherType;
import org.bukkit.block.banner.Pattern;
import org.bukkit.block.banner.PatternType;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BannerMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.gui.ConfirmMenu;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.buildbattle.PlotBounds.Cell;

/** Builder menus and isolated visual decorations. */
final class PlotTools {
    enum Pose {
        UPRIGHT(0, 0), TILTED(.35f, .4f), FLAT((float) (Math.PI / 2), 0);

        final float pitch;
        final float roll;

        Pose(float pitch, float roll) {
            this.pitch = pitch;
            this.roll = roll;
        }

        Transformation transform(boolean block) {
            return new Transformation(block ? new Vector3f(-.3f, 0, -.3f) : new Vector3f(),
                new Quaternionf().rotationXYZ(pitch, 0, roll), new Vector3f(.6f), new Quaternionf());
        }
    }

    private static final double DISPLAY_REACH = 6;
    private static final List<Material> FLOORS = List.of(Plot.FLOOR, Material.GRASS_BLOCK, Material.SANDSTONE,
        Material.MUD_BRICKS, Material.DEEPSLATE_TILES, Material.DARK_OAK_PLANKS, Material.BAMBOO_MOSAIC,
        Material.PALE_OAK_PLANKS, Material.CUT_COPPER, Material.WHITE_CONCRETE, Material.LIGHT_BLUE_CONCRETE,
        Material.BLACK_CONCRETE);
    private static final List<Material> HEADS = List.of(Material.SKELETON_SKULL, Material.WITHER_SKELETON_SKULL,
        Material.ZOMBIE_HEAD, Material.CREEPER_HEAD, Material.PIGLIN_HEAD, Material.DRAGON_HEAD);
    private static final List<Material> BANNERS = List.of(Material.WHITE_BANNER, Material.BLACK_BANNER,
        Material.CYAN_BANNER, Material.BLUE_BANNER, Material.LIME_BANNER, Material.RED_BANNER,
        Material.PURPLE_BANNER, Material.YELLOW_BANNER, Material.ORANGE_BANNER);

    private final NexusApi api;
    private final BuildMatch match;
    private final BuildText text;

    PlotTools(NexusApi api, BuildMatch match) {
        this.api = api;
        this.match = match;
        this.text = match.text();
    }

    int open(Player player) {
        return edit(player, plot -> api.menus().open(player, new Menu(text.text(player, "tools.title"), 1) {
            @Override protected void render(MenuView view) {
                button(view, 0, Material.GRASS_BLOCK, "floor", () -> api.menus().open(player, floors(player)));
                button(view, 1, Material.CLOCK, "time", () -> time(player));
                button(view, 2, Material.WATER_BUCKET, "weather", () -> weather(player));
                button(view, 3, Material.GLOWSTONE_DUST, "particles", () -> particles(player));
                button(view, 4, Material.PLAYER_HEAD, "heads", () -> api.menus().open(player, heads(player)));
                button(view, 5, Material.CYAN_BANNER, "banners", () -> api.menus().open(player, banners(player)));
                button(view, 6, Material.AMETHYST_SHARD, "displays", () -> text.tell(player, "tools.display-help"));
                button(view, 8, Material.BARRIER, "reset", () -> resetMenu(player));
            }
        }));
    }

    private void button(MenuView view, int slot, Material material, String name, Runnable click) {
        Player player = view.viewer();
        var icon = ItemStack.of(material);
        icon.editMeta(meta -> meta.displayName(text.text(player, "tools." + name)));
        view.set(slot, icon, input -> edit(player, plot -> click.run()));
    }

    private Menu floors(Player player) {
        return new Menu(text.text(player, "tools.floor"), Math.ceilDiv(FLOORS.size(), 9)) {
            @Override protected void render(MenuView view) {
                int slot = 0;
                for (Material material : FLOORS) {
                    view.set(slot++, ItemStack.of(material), click -> edit(player, plot -> {
                        match.board().floor(plot, material);
                        view.close();
                        text.tell(player, "tools.floor-set", component("material", Component.translatable(material.translationKey())));
                    }));
                }
            }
        };
    }

    private Menu heads(Player player) {
        return new Menu(text.text(player, "tools.heads"), 1) {
            @Override protected void render(MenuView view) {
                int slot = 0;
                for (Material material : HEADS) give(view, slot++, () -> ItemStack.of(material));
                give(view, slot, () -> {
                    var head = ItemStack.of(Material.PLAYER_HEAD);
                    head.editMeta(SkullMeta.class, meta -> meta.setPlayerProfile(player.getPlayerProfile()));
                    return head;
                });
            }
        };
    }

    private Menu banners(Player player) {
        return new Menu(text.text(player, "tools.banners"), 3) {
            @Override protected void render(MenuView view) {
                for (int slot = 0; slot < BANNERS.size(); slot++) {
                    Material material = BANNERS.get(slot);
                    give(view, slot, () -> ItemStack.of(material));
                    give(view, slot + 9, () -> banner(material, PatternType.CIRCLE));
                    give(view, slot + 18, () -> banner(material, PatternType.STRIPE_DOWNRIGHT));
                }
            }
        };
    }

    private static ItemStack banner(Material material, PatternType pattern) {
        var item = ItemStack.of(material);
        item.editMeta(BannerMeta.class,
            meta -> meta.addPattern(new Pattern(material == Material.WHITE_BANNER ? DyeColor.BLACK : DyeColor.WHITE, pattern)));
        return item;
    }

    private void give(MenuView view, int slot, Supplier<ItemStack> item) {
        Player player = view.viewer();
        var stack = item.get();
        view.set(slot, stack, click -> edit(player, plot -> {
            if (!player.getInventory().addItem(stack.clone()).isEmpty()) text.tell(player, "tools.inventory-full");
        }));
    }

    private void time(Player player) {
        edit(player, plot -> {
            plot.time = plot.time == Plot.DAY ? 12000 : plot.time == 12000 ? 18000 : Plot.DAY;
            match.atmosphere(plot);
            text.tell(player, "tools.time-changed", component("value",
                text.text(player, plot.time == Plot.DAY ? "tools.day" : plot.time == 12000 ? "tools.sunset" : "tools.night")));
        });
    }

    private void weather(Player player) {
        edit(player, plot -> {
            plot.weather = plot.weather == WeatherType.CLEAR ? WeatherType.DOWNFALL : WeatherType.CLEAR;
            match.atmosphere(plot);
            text.tell(player, "tools.weather-changed",
                component("value", text.text(player, plot.weather == WeatherType.CLEAR ? "tools.clear" : "tools.rain")));
        });
    }

    private void particles(Player player) {
        edit(player, plot -> {
            plot.particles = plot.particles == null ? Particle.END_ROD
                : plot.particles == Particle.END_ROD ? Particle.CHERRY_LEAVES : null;
            var label = plot.particles == null ? "tools.off"
                : plot.particles == Particle.END_ROD ? "tools.sparkles" : "tools.petals";
            text.tell(player, "tools.particles-changed", component("value", text.text(player, label)));
        });
    }

    private void resetMenu(Player player) {
        api.menus().open(player, new ConfirmMenu(text.text(player, "tools.reset-confirm"),
            api.menus(), api.messages(), who -> edit(who, plot -> {
                match.board().reset(plot);
                match.atmosphere(plot);
                text.tell(who, "tools.reset-started");
            })));
    }

    int decorate(Player player, boolean block, Pose pose) {
        return edit(player, plot -> {
            if (plot.decorations.size() >= match.plotRules().displays()) {
                text.tell(player, "tools.display-limit", number("count", match.plotRules().displays()));
                return;
            }
            var held = player.getInventory().getItemInMainHand().getType();
            if (held.isAir() || block && !PlotProtection.safe(held)) {
                text.tell(player, "tools.display-hold");
                return;
            }
            var support = player.getTargetBlockExact((int) DISPLAY_REACH, FluidCollisionMode.NEVER);
            if (support == null) {
                text.tell(player, "tools.display-target");
                return;
            }
            var at = support.getLocation().add(.5, 1.1, .5);
            if (!plot.bounds.edit(new Cell(at.getBlockX(), at.getBlockY(), at.getBlockZ()))) {
                text.tell(player, "tools.display-target");
                return;
            }
            Display display;
            if (block) {
                display = player.getWorld().spawn(at, BlockDisplay.class, entity -> {
                    entity.setBlock(held.createBlockData());
                    configure(entity, pose, true);
                });
            } else {
                display = player.getWorld().spawn(at, ItemDisplay.class, entity -> {
                    entity.setItemStack(ItemStack.of(held));
                    entity.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
                    configure(entity, pose, false);
                });
            }
            plot.decorations.add(display);
            text.tell(player, "tools.display-placed");
        });
    }

    private static void configure(Display display, Pose pose, boolean block) {
        display.setPersistent(false);
        display.setTransformation(pose.transform(block));
        display.setViewRange(.5f);
    }

    int removeDisplay(Player player) {
        return edit(player, plot -> {
            var target = player.getTargetBlockExact((int) DISPLAY_REACH, FluidCollisionMode.NEVER);
            if (target != null) {
                var at = target.getLocation().add(.5, 1.1, .5);
                for (var iterator = plot.decorations.iterator(); iterator.hasNext();) {
                    var decoration = iterator.next();
                    if (decoration.getLocation().distanceSquared(at) > .3) continue;
                    decoration.remove();
                    iterator.remove();
                    text.tell(player, "tools.display-removed");
                    return;
                }
            }
            text.tell(player, "tools.display-target");
        });
    }

    private int edit(Player player, Consumer<Plot> action) {
        Plot plot = match.editable(player);
        if (plot == null) {
            text.tell(player, "tools.unavailable");
            return 0;
        }
        action.accept(plot);
        return 1;
    }
}
