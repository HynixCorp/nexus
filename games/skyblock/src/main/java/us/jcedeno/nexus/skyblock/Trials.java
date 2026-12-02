package us.jcedeno.nexus.skyblock;

import java.util.HashMap;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Breeze;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

final class Trials {
    private final SkyBlockRealm realm;
    private final NamespacedKey mark;
    private final Map<java.util.UUID, Breeze> active = new HashMap<>();

    Trials(SkyBlockRealm realm) {
        this.realm = realm;
        mark = new NamespacedKey(realm.plugin, "trial_window");
    }

    boolean open(Island island) {
        return realm.config.trial().active(SkyBlockRealm.now()) && island.level(realm.config) >= realm.config.trial().level();
    }

    private long window() {
        return realm.config.trial().window(SkyBlockRealm.now());
    }

    private String stamp(Island island) {
        return island.id + ":" + window();
    }

    void visit(Player player, Island island) {
        if (island == null || !island.role(player.getUniqueId()).progresses() || !open(island)) {
            realm.send(player, "trial-closed", SkyBlockRealm.value("level", realm.config.trial().level()));
        } else if (realm.lagging()) {
            realm.send(player, "lag");
        } else {
            realm.travel(player, island, realm.terrain.trial(island.slot), true);
        }
    }

    void arrived(Island island) {
        if (!open(island) || realm.lagging()) return;
        if (island.trialWindow != window()) {
            island.trialWindow = window();
            island.trialKills = 0;
            realm.changed();
        }
        var at = realm.terrain.location(realm.terrain.trial(island.slot));
        for (var entity : at.getChunk().getEntities()) {
            if (entity instanceof Breeze breeze && trialMob(breeze)
                && !stamp(island).equals(breeze.getPersistentDataContainer().get(mark, PersistentDataType.STRING))) {
                breeze.remove();
            }
        }
        long present = active.values().stream().filter(mob -> mob.isValid()
            && stamp(island).equals(mob.getPersistentDataContainer().get(mark, PersistentDataType.STRING))).count();
        int target = realm.config.trial().breezes() - island.trialKills;
        for (int i = (int) present; i < target; i++) {
            var position = at.clone().add(i % 2 == 0 ? 3 : -3, 0, (i / 2) % 4 - 2);
            realm.terrain.world.spawn(position, Breeze.class, CreatureSpawnEvent.SpawnReason.CUSTOM, false, mob -> {
                mob.getPersistentDataContainer().set(mark, PersistentDataType.STRING, stamp(island));
                mob.setPersistent(true);

            });
        }
    }

    boolean trialMob(Breeze breeze) {
        return breeze.getPersistentDataContainer().has(mark, PersistentDataType.STRING);
    }

    void track(Breeze mob) {
        if (trialMob(mob)) active.put(mob.getUniqueId(), mob);
    }

    void untrack(Breeze mob) {
        active.remove(mob.getUniqueId());
    }

    void retire(int slot) {
        active.values().stream().filter(mob -> {
            var at = mob.getLocation();
            return realm.terrain.grid.slotAt(at.getBlockX(), at.getBlockZ()) == slot;
        }).toList().forEach(Breeze::remove);
    }

    void tick() {
        for (Player player : realm.terrain.world.getPlayers()) {
            var zone = realm.zone(player.getLocation());
            if (zone != null && zone.trial() && !realm.admitted(player, player.getLocation())) realm.lobby(player);
        }
        active.values().stream().filter(mob -> {
            var zone = realm.zone(mob.getLocation());
            var island = zone == null ? null : realm.island(zone.slot());
            return island == null || !open(island)
                || !stamp(island).equals(mob.getPersistentDataContainer().get(mark, PersistentDataType.STRING));
        }).toList().forEach(Breeze::remove);
    }

    void killed(EntityDeathEvent event, Breeze mob) {
        if (!trialMob(mob)) return;
        event.getDrops().clear();
        event.setDroppedExp(0);
        var zone = realm.zone(mob.getLocation());
        var island = zone == null ? null : realm.island(zone.slot());
        Player killer = mob.getKiller();
        if (island == null || killer == null || !island.role(killer.getUniqueId()).progresses() || !open(island)
            || island.trialWindow != window() || island.trialKills >= realm.config.trial().breezes()
            || !stamp(island).equals(mob.getPersistentDataContainer().get(mark, PersistentDataType.STRING))) return;
        island.trialKills++;
        if (island.trialKills == realm.config.trial().breezes()) {
            var id = killer.getUniqueId();
            var item = ItemStack.of(Material.OMINOUS_TRIAL_KEY);
            item.editPersistentDataContainer(pdc -> pdc.set(mark, PersistentDataType.STRING, stamp(island)));
            realm.state.deliver(id, MarketItems.encode(item));
            realm.changed(() -> {
                var online = Bukkit.getPlayer(id);
                if (online != null) realm.send(online, "trial-key");
            });
        } else realm.changed();
    }

    boolean bound(ItemStack item) {
        return item.getPersistentDataContainer().has(mark, PersistentDataType.STRING);
    }

    void vault(Player player, Island island, org.bukkit.Location at) {
        var id = player.getUniqueId();
        var held = player.getInventory().getItemInMainHand();
        if (!open(island) || !island.role(id).progresses() || realm.items.locked(player) || island.trialPaid == window()
            || island.trialWindow != window() || island.trialKills < realm.config.trial().breezes()
            || held.getType() != Material.OMINOUS_TRIAL_KEY
            || !stamp(island).equals(held.getPersistentDataContainer().get(mark, PersistentDataType.STRING))) {
            realm.send(player, "trial-vault-locked");
            return;
        }
        var checkpoint = realm.items.stage(realm.state, player, realm.items.extract(player, 1));
        island.trialPaid = window();
        realm.state.credit(id, realm.config.trial().coins());
        realm.deliver(id, realm.config.trial().items());
        realm.audit("trial_vault", id, 0, realm.config.trial().coins());
        realm.changed(() -> {
            realm.recoverMarket(id, checkpoint);
            realm.send(player, "trial-vault-open");
            if (player.isOnline()) realm.api.cosmetics().objective(player, at, "trial_vault");
        });
    }
}
