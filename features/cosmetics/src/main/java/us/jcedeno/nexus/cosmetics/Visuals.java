package us.jcedeno.nexus.cosmetics;

import io.papermc.paper.datacomponent.DataComponentTypes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.SoundCategory;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import us.jcedeno.nexus.core.bedrock.PlayerUi;

final class Visuals {
    private record Shown(Display entity, Player owner, String itemId, boolean preview, long expires,
                         Set<Player> viewers) {}

    private final Plugin plugin;
    private final Settings settings;
    private final Predicate<UUID> hidesOthers;
    private final DoubleSupplier tps;
    private final VisualBudget budget;
    private final Map<UUID, Shown> companions = new HashMap<>();
    private final Map<UUID, Shown> previews = new HashMap<>();

    Visuals(Plugin plugin, Settings settings, Predicate<UUID> hidesOthers, DoubleSupplier tps) {
        this.plugin = plugin;
        this.settings = settings;
        this.hidesOthers = hidesOthers;
        this.tps = tps;
        budget = new VisualBudget(settings);
    }

    boolean active() {
        return budget.start(Bukkit.getCurrentTick(), tps);
    }

    boolean emit(Player owner, Location at, Catalog.Effect effect, boolean personal, boolean sound) {
        return emit(owner.getUniqueId(), owner, at, effect, personal, sound);
    }

    boolean emit(UUID source, Player owner, Location at, Catalog.Effect effect, boolean personal, boolean sound) {
        if (!active() || at.getWorld() == null) return false;
        boolean played = owner != null && canView(owner, owner, at) && emitTo(owner, source, at, effect, sound);
        if (personal || !budget.hasParticles(source)) return played;
        for (var viewer : at.getNearbyPlayers(settings.viewDistance())) {
            if (viewer != owner && canView(viewer, owner, at)) {
                played |= emitTo(viewer, source, at, effect, sound);
                if (!budget.hasParticles(source)) break;
            }
        }
        return played;
    }

    private boolean emitTo(Player viewer, UUID source, Location at, Catalog.Effect effect, boolean sound) {
        int count = budget.particles(source, viewer.getUniqueId(), effect.count());
        if (count <= 0) return false;
        double spread = effect.spread();
        if (PlayerUi.isBedrock(viewer)) {
            viewer.spawnParticle(Particle.HAPPY_VILLAGER, at, Math.min(4, count), spread, spread, spread, 0.006);
        } else {
            viewer.spawnParticle(effect.particle(), at, count, spread, spread, spread, 0.006, effect.dust());
        }
        if (sound && effect.sound() != null) viewer.playSound(at, effect.sound(), SoundCategory.PLAYERS, .45f, 1f);
        return true;
    }

    private boolean canView(Player viewer, Player owner, Location at) {
        if (!viewer.isOnline() || !viewer.getWorld().equals(at.getWorld())) return false;
        if (viewer != owner) {
            if (hidesOthers.test(viewer.getUniqueId())) return false;
            if (owner != null && (!viewer.canSee(owner) || owner.isInvisible() || owner.getGameMode() == GameMode.SPECTATOR)) {
                return false;
            }
        }
        int clientDistance = Math.max(1, viewer.getClientViewDistance()) * 16;
        int range = Math.min(settings.viewDistance(), clientDistance);
        return viewer.getLocation().distanceSquared(at) <= range * range;
    }

    boolean previewDisplay(Player owner, Catalog.Item item, long tick) {
        if (PlayerUi.isBedrock(owner) || !active()) return false;
        remove(previews.remove(owner.getUniqueId()));
        Location at = owner.getEyeLocation();
        at.add(at.getDirection().multiply(2));
        long expires = tick + settings.previewTicks();
        Shown shown = item.cage() != null
            ? spawn(owner, at, item, true, expires, BlockDisplay.class, block -> {
                block.setBlock(item.cage().createBlockData());
                block.setTransformation(new Transformation(new Vector3f(-.275f, -.275f, -.275f), new Quaternionf(),
                    new Vector3f(.55f), new Quaternionf()));
            })
            : model(owner, at, item, true, expires);
        if (shown == null) return false;
        previews.put(owner.getUniqueId(), shown);
        updateVisibility(shown, at);
        return true;
    }

    void companion(Player owner, Catalog.Item item) {
        UUID id = owner.getUniqueId();
        var current = companions.get(id);
        if (item == null || !active() || owner.isInvisible() || owner.isDead()
            || owner.getGameMode() == GameMode.SPECTATOR) {
            remove(companions.remove(id));
            return;
        }
        boolean hat = item.model().style() == Catalog.DisplayStyle.HAT;
        Location at = companionPosition(owner, hat);
        if (current != null && (!current.itemId().equals(item.id()) || !current.entity().isValid()
            || !current.entity().getWorld().equals(owner.getWorld()) || !loaded(at))) {
            remove(companions.remove(id));
            current = null;
        }
        if (current == null) {
            current = model(owner, at, item, false, Long.MAX_VALUE);
            if (current == null) return;
            companions.put(id, current);
        } else if (!at.equals(current.entity().getLocation()) && !current.entity().teleport(at)) {
            remove(companions.remove(id));
            return;
        }
        updateVisibility(current, at);
    }

    private static Location companionPosition(Player owner, boolean hat) {
        if (hat) {
            return owner.getEyeLocation().add(0, .48, 0).setRotation(owner.getYaw(), 0);
        }
        Location at = owner.getLocation();
        double yaw = Math.toRadians(at.getYaw());
        return at.add(Math.cos(yaw) * .78, 1.05, Math.sin(yaw) * .78).setRotation(at.getYaw(), 0);
    }

    private Shown model(Player owner, Location at, Catalog.Item item, boolean preview, long expires) {
        var spec = item.model();
        return spawn(owner, at, item, preview, expires, ItemDisplay.class, display -> {
            var stack = new ItemStack(spec.material());
            stack.setData(DataComponentTypes.ITEM_MODEL, spec.key());
            display.setItemStack(stack);
            display.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            display.setTransformation(new Transformation(new Vector3f(), new Quaternionf(),
                new Vector3f(spec.scale()), new Quaternionf()));
        });
    }

    private <T extends Display> Shown spawn(Player owner, Location at, Catalog.Item item, boolean preview,
                                            long expires, Class<T> type, Consumer<T> configure) {
        UUID id = owner.getUniqueId();
        int count = (companions.containsKey(id) ? 1 : 0) + (previews.containsKey(id) ? 1 : 0);
        if (!loaded(at) || !budget.display(id, count, companions.size() + previews.size())) return null;
        T display = at.getWorld().spawn(at, type, entity -> {
            entity.setVisibleByDefault(false);
            entity.setPersistent(false);
            entity.setGravity(false);
            entity.setTeleportDuration(preview ? 0 : settings.followTicks());
            configure.accept(entity);
        });
        return new Shown(display, owner, item.id(), preview, expires, new HashSet<>());
    }

    private static boolean loaded(Location at) {
        return at.getWorld() != null && at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4);
    }

    private void updateVisibility(Shown shown, Location at) {
        Iterator<Player> previous = shown.viewers().iterator();
        while (previous.hasNext()) {
            var viewer = previous.next();
            if (PlayerUi.isBedrock(viewer) || !canView(viewer, shown.owner(), at)) {
                if (viewer.isOnline()) viewer.hideEntity(plugin, shown.entity());
                previous.remove();
            }
        }
        if (shown.preview()) {
            show(shown, shown.owner(), at);
            return;
        }
        for (Player viewer : at.getNearbyPlayers(settings.viewDistance())) {
            show(shown, viewer, at);
        }
    }

    private void show(Shown shown, Player viewer, Location at) {
        if (!PlayerUi.isBedrock(viewer) && canView(viewer, shown.owner(), at) && shown.viewers().add(viewer)) {
            viewer.showEntity(plugin, shown.entity());
        }
    }

    void tick(long tick) {
        if (!active()) {
            clear();
            return;
        }
        previews.values().removeIf(shown -> {
            if (tick < shown.expires() && shown.entity().isValid() && shown.owner().isOnline()
                && canView(shown.owner(), shown.owner(), shown.entity().getLocation())) return false;
            remove(shown);
            return true;
        });
    }

    void quit(UUID id) {
        remove(companions.remove(id));
        remove(previews.remove(id));
    }

    void hideFrom(Player viewer) {
        for (Shown shown : companions.values()) {
            if (shown.owner() != viewer && shown.viewers().remove(viewer)) viewer.hideEntity(plugin, shown.entity());
        }
    }

    void clear() {
        companions.values().forEach(Visuals::remove);
        previews.values().forEach(Visuals::remove);
        companions.clear();
        previews.clear();
    }

    private static void remove(Shown shown) {
        if (shown != null) shown.entity().remove();
    }
}
