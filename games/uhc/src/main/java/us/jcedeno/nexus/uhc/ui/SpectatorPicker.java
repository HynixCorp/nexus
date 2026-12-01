package us.jcedeno.nexus.uhc.ui;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import us.jcedeno.nexus.uhc.match.UhcMatch;

/**
 * Player picker for spectators. Paper delivers a spectator's inventory click already cancelled, and the shared
 * menu service skips cancelled clicks, so this menu routes its own clicks.
 */
public final class SpectatorPicker implements Listener {
    static final int PAGE_SIZE = 45;
    private static final int PREVIOUS = 45;
    private static final int CLOSE = 49;
    private static final int NEXT = 53;
    private final UhcMatch match;

    /** Creates the picker. Register it as a listener before opening it. */
    public SpectatorPicker(UhcMatch match) { this.match = match; }

    /** Shows living contenders, grouped by team, starting at the given page. */
    public void open(Player viewer, int page) {
        var teams = match.session().teams();
        List<Player> targets = match.session().alive().stream().flatMap(entrant -> entrant.player().stream())
                .filter(match::playing)
                .sorted(Comparator.comparing((Player target) -> teams.teamOf(target.getUniqueId())
                        .map(team -> team.id()).orElse("")).thenComparing(Player::getName))
                .toList();
        int pages = Math.max(1, Math.ceilDiv(targets.size(), PAGE_SIZE));
        int shown = Math.clamp(page, 0, pages - 1);
        var view = new View(viewer.getUniqueId(), shown);
        view.inventory = Bukkit.createInventory(view, 54, match.text().get(viewer, "menu.spectate"));
        var hints = List.of(plain(match.text().get(viewer, "menu.spectate-teleport")),
                plain(match.text().get(viewer, "menu.spectate-follow")));
        for (int index = shown * PAGE_SIZE; index < Math.min(targets.size(), (shown + 1) * PAGE_SIZE); index++) {
            Player target = targets.get(index);
            view.targets[index - shown * PAGE_SIZE] = target.getUniqueId();
            ItemStack head = ItemStack.of(Material.PLAYER_HEAD);
            head.editMeta(SkullMeta.class, meta -> {
                meta.setPlayerProfile(target.getPlayerProfile());
                var color = teams.teamSize() > 1 ? teams.teamOf(target.getUniqueId()).map(team -> team.color()).orElse(null) : null;
                meta.displayName(plain(Component.text(target.getName()).color(color)));
                meta.lore(hints);
            });
            view.inventory.setItem(index - shown * PAGE_SIZE, head);
        }
        if (shown > 0) view.inventory.setItem(PREVIOUS, button(viewer, Material.ARROW, "menu.previous"));
        if (shown + 1 < pages) view.inventory.setItem(NEXT, button(viewer, Material.ARROW, "menu.next"));
        view.inventory.setItem(CLOSE, button(viewer, Material.BARRIER, "menu.close"));
        viewer.openInventory(view.inventory);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof View view)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player viewer) || !viewer.getUniqueId().equals(view.viewer)) return;
        int slot = event.getRawSlot();
        boolean follow = event.isRightClick();
        // Paper forbids changing the open inventory inside the click event.
        Bukkit.getScheduler().runTask(match.plugin(), () -> select(viewer, view, slot, follow));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof View) event.setCancelled(true);
    }

    private void select(Player viewer, View view, int slot, boolean follow) {
        if (!viewer.isOnline() || viewer.getOpenInventory().getTopInventory().getHolder(false) != view) return;
        if (slot == CLOSE) {
            viewer.closeInventory();
        } else if (slot == PREVIOUS && view.page > 0) {
            open(viewer, view.page - 1);
        } else if (slot == NEXT && view.inventory.getItem(NEXT) != null) {
            open(viewer, view.page + 1);
        } else if (slot >= 0 && slot < PAGE_SIZE && view.targets[slot] != null) {
            Player target = Bukkit.getPlayer(view.targets[slot]);
            viewer.closeInventory();
            if (target == null || !match.playing(target) || !match.session().spectators().isSpectator(viewer)) return;
            if (follow) match.spectate(viewer, target);
            else viewer.teleportAsync(target.getLocation());
        }
    }

    private ItemStack button(Player viewer, Material material, String key) {
        ItemStack item = ItemStack.of(material);
        item.editMeta(meta -> meta.displayName(plain(match.text().get(viewer, key))));
        return item;
    }

    private static Component plain(Component text) { return text.decoration(TextDecoration.ITALIC, false); }

    private static final class View implements InventoryHolder {
        private final UUID viewer;
        private final int page;
        private final UUID[] targets = new UUID[PAGE_SIZE];
        private Inventory inventory;

        private View(UUID viewer, int page) {
            this.viewer = viewer;
            this.page = page;
        }

        @Override public Inventory getInventory() { return inventory; }
    }
}
