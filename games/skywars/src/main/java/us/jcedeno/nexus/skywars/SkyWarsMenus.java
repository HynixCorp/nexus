package us.jcedeno.nexus.skywars;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.skywars.SkyWarsKits.Kit;

/** Per-player kit picker and validated loadout application. */
final class SkyWarsMenus {
    private final NexusApi api;
    private final SkyWarsKits kits;
    private final Predicate<Player> canSelect;
    private final Map<UUID, Kit> selected = new HashMap<>();

    SkyWarsMenus(NexusApi api, SkyWarsKits kits, Predicate<Player> canSelect) {
        this.api = api;
        this.kits = kits;
        this.canSelect = canSelect;
    }

    int openKits(Player player) {
        if (!canSelect.test(player)) {
            player.sendMessage(SkyWarsText.text(api, player, "kit.unavailable"));
            return 0;
        }
        api.menus().open(player, new KitMenu(player));
        return 1;
    }

    void equip(Player player, long seed) {
        kit(player).equip(player, new SplittableRandom(seed ^ player.getUniqueId().getLeastSignificantBits()));
    }

    Component selectedName(Player player) {
        return name(player, kit(player));
    }

    private Kit kit(Player player) {
        return kits.selected(selected.get(player.getUniqueId()), player);
    }

    private Component name(Player player, Kit kit) {
        var key = switch (kit.id()) {
            case "default", "archer", "builder", "knight", "enchanter", "pyro", "armorer" -> "kit.names." + kit.id();
            default -> "kit.custom-name";
        };
        return SkyWarsText.text(api, player, key, Placeholder.unparsed("name", kit.id()));
    }

    private final class KitMenu extends Menu {
        KitMenu(Player viewer) {
            super(SkyWarsText.text(api, viewer, "kit.title"), Math.ceilDiv(kits.all().size(), 9));
        }

        @Override
        protected void render(MenuView view) {
            Player player = view.viewer();
            Kit active = kit(player);
            int slot = 0;
            for (Kit kit : kits.all()) {
                ItemStack icon = ItemStack.of(kit.icon());
                String state = active == kit ? "selected" : kit.accessible(player) ? "available" : "locked";
                icon.editMeta(meta -> {
                    meta.displayName(name(player, kit));
                    meta.lore(List.of(SkyWarsText.text(api, player, "kit." + state)));
                    meta.setEnchantmentGlintOverride(active == kit);
                });
                view.set(slot++, icon, click -> {
                    if (canSelect.test(player) && kit.accessible(player)) {
                        selected.put(player.getUniqueId(), kit);
                        view.refresh();
                    }
                });
            }
        }
    }
}
