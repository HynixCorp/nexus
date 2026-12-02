package us.jcedeno.nexus.walls;

import com.google.protobuf.ByteString;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.CrossbowMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;

final class Abilities {
    enum Role {
        SLIPSTREAM, BELLFORGE, REEDWATCH, KILNHAND, DEWKEEPER;
        String id() { return name().toLowerCase(Locale.ROOT); }
        static Role read(String id) {
            for (Role role : values()) if (role.id().equals(id)) return role;
            return SLIPSTREAM;
        }
    }

    private final WallsMatch match;
    private final Map<UUID, Role> choices = new HashMap<>();
    private final Map<UUID, Long> ready = new HashMap<>();
    private final Map<UUID, Batch> batches = new HashMap<>();
    private final NamespacedKey preference;
    private PaperPreferences.Watch watch;
    private record Batch(long next, int remaining) {}

    Abilities(WallsMatch match) {
        this.match = match;
        Plugin plugin = match.game.plugin();
        preference = new NamespacedKey(plugin, "class");
        var service = plugin.getServer().getServicesManager().load(PaperPreferences.class);
        if (service != null && match.rules.classes()) watch = service.watch(plugin, "walls.class", (p, state) -> {
            if (match.inLobby()) state.getDocumentsList().stream().filter(d -> d.getSlot() == 0).findFirst()
                .ifPresent(d -> choices.putIfAbsent(p.getUniqueId(), Role.read(d.getData().toStringUtf8())));
        }, (p, e) -> {});
    }

    Role role(Player p) {
        return choices.getOrDefault(p.getUniqueId(), watch == null
            ? Role.read(p.getPersistentDataContainer().get(preference, PersistentDataType.STRING)) : Role.SLIPSTREAM);
    }

    int select(Player p, Role role) {
        if (!match.rules.classes() || !match.inLobby()) return match.tell(p, "locked");
        choices.put(p.getUniqueId(), role);
        match.tell(p, "guide." + role.id());
        if (watch == null) p.getPersistentDataContainer().set(preference, PersistentDataType.STRING, role.id());
        else if (watch.snapshot(p).isPresent()) Schedulers.onMain(match.game.plugin(),
            watch.save(p, 0, ByteString.copyFromUtf8(role.id())), (saved, error) -> {
                if (p.isOnline() && error != null) match.tell(p, "unsaved");
            });
        else match.tell(p, "unsaved");
        return match.tell(p, "picked", component("role", match.text(p, "roles." + role.id())));
    }

    void kit(Player p) {
        switch (role(p)) {
            case BELLFORGE -> give(p, Material.MACE, 1);
            case REEDWATCH -> {
                give(p, Material.CROSSBOW, 1);
                give(p, Material.ARROW, value(Role.REEDWATCH, "arrows", 2));
            }
            case DEWKEEPER -> give(p, Material.BRUSH, 1);
            default -> { }
        }
    }

    private int value(Role role, String setting, int fallback) {
        return match.rules.settings().integer("walls.class." + role.id() + "." + setting, fallback, 1, 600);
    }

    private static boolean give(Player p, Material item, int count) {
        return p.getInventory().addItem(new ItemStack(item, Math.min(count, item.getMaxStackSize()))).isEmpty();
    }

    int activate(Player p) {
        if (!match.rules.classes() || !match.fighter(p)) return match.tell(p, "unavailable");
        UUID id = p.getUniqueId();
        long now = match.clock;
        if (now < ready.getOrDefault(id, 0L)) return match.tell(p, "cooldown",
            WallsMatch.number("seconds", Math.ceilDiv(ready.get(id) - now, 20)));
        var role = role(p);
        boolean used = switch (role) {
            case SLIPSTREAM -> give(p, Material.WIND_CHARGE, value(role, "charges", 1));
            case BELLFORGE -> {
                if (p.getInventory().getItemInMainHand().getType() != Material.MACE) yield false;
                p.addPotionEffect(new PotionEffect(PotionEffectType.RESISTANCE, 20 * value(role, "guard-seconds", 4), 0));
                yield true;
            }
            case REEDWATCH -> {
                ItemStack bow = p.getInventory().getItemInMainHand();
                if (!(bow.getItemMeta() instanceof CrossbowMeta meta) || meta.hasChargedProjectiles()) yield false;
                meta.addChargedProjectile(new ItemStack(Material.ARROW));
                bow.setItemMeta(meta);
                yield true;
            }
            case KILNHAND -> {
                if (batches.containsKey(id) || !supply(id)) yield false;
                int count = value(role, "batches", 3);
                if (count > 1) batches.put(id, new Batch(now + interval(), count - 1));
                yield true;
            }
            case DEWKEEPER -> {
                if (p.getInventory().getItemInMainHand().getType() != Material.BRUSH) yield false;
                int radius = value(role, "radius", 6), heal = value(role, "heal", 5);
                boolean healed = false;
                for (Player ally : match.basin.world.getPlayers()) {
                    if (!match.fighter(ally) || match.side(p) != match.side(ally)
                        || p.getLocation().distanceSquared(ally.getLocation()) > radius * radius) continue;
                    double health = ally.getHealth(), maximum = ally.getAttribute(Attribute.MAX_HEALTH).getValue();
                    if (health >= maximum) continue;
                    ally.setHealth(Math.min(maximum, health + heal));
                    healed = true;
                }
                yield healed;
            }
        };
        if (!used) return match.tell(p, "unavailable");
        ready.put(id, now + 20L * value(role, "cooldown-seconds", 30));
        match.game.stat(id, role.id() + "_activations", 1);
        return match.tell(p, "skill", component("role", match.text(p, "roles." + role.id())));
    }

    private int interval() { return value(Role.KILNHAND, "interval-seconds", 4) * 20; }

    private boolean supply(UUID id) {
        Material product = Material.valueOf(match.rules.settings().string("walls.class.kilnhand.product", "BREAD"));
        if (!match.basin.supply(match.sides.get(id), product)) return false;
        match.game.stat(id, "supplies_produced", 1);
        return true;
    }

    void tick(long tick) {
        for (var iter = batches.entrySet().iterator(); iter.hasNext();) {
            var entry = iter.next();
            var batch = entry.getValue();
            if (tick < batch.next) continue;
            if (!supply(entry.getKey()) || batch.remaining == 1) iter.remove();
            else entry.setValue(new Batch(tick + interval(), batch.remaining - 1));
        }
    }

    void leftLobby(Player player) { choices.remove(player.getUniqueId()); }

    void close() { if (watch != null) watch.close(); }
}
