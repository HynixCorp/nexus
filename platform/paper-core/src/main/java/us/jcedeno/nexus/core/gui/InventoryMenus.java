package us.jcedeno.nexus.core.gui;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import net.kyori.adventure.sound.Sound;
import us.jcedeno.nexus.core.bedrock.MenuForm;
import us.jcedeno.nexus.core.bedrock.PlayerUi;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/** Inventory-based menu service owned by NexusCore. */
public final class InventoryMenus implements MenuService, Listener, AutoCloseable {
    private final Plugin plugin;
    private final Map<UUID, Navigation> players = new HashMap<>();
    private final long cooldownNanos;
    private final Sound clickSound;
    private boolean closed;

    /** Registers click routing with the supplied cooldown and optional sound. */
    public InventoryMenus(Plugin plugin, long cooldownMillis, Sound clickSound) {
        this.plugin = plugin;
        this.cooldownNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0, cooldownMillis));
        this.clickSound = clickSound;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public void open(Player player, Menu menu) {
        sync(() -> {
            if (closed || !player.isOnline()) return;
            Navigation navigation = players.computeIfAbsent(player.getUniqueId(), ignored -> new Navigation());
            if (navigation.current != null && navigation.current.menu != menu) {
                if (navigation.history.size() == 32) navigation.history.removeFirst();
                navigation.history.addLast(navigation.current.menu);
            }
            show(player, navigation, menu);
        });
    }

    @Override
    public void back(Player player) {
        sync(() -> {
            Navigation navigation = players.get(player.getUniqueId());
            if (navigation == null) return;
            Menu previous = navigation.history.pollLast();
            if (previous == null) dismiss(player);
            else show(player, navigation, previous);
        });
    }

    @Override
    public void closeAll() {
        sync(() -> java.util.List.copyOf(players.values()).forEach(navigation -> {
            if (navigation.current != null) dismiss(navigation.current.player);
        }));
    }

    @Override
    public void close() {
        sync(() -> {
            closed = true;
            closeAll();
            HandlerList.unregisterAll(this);
        });
    }

    private void sync(Runnable action) {
        if (Bukkit.isPrimaryThread()) action.run();
        else if (plugin.isEnabled()) plugin.getServer().getScheduler().runTask(plugin, action);
    }

    private void show(Player player, Navigation navigation, Menu menu) {
        PlayerView old = navigation.current;
        PlayerView view = new PlayerView(player, menu);
        navigation.current = view;
        if (old != null) old.finish();
        if (!view.current()) return;
        if (view.form && old != null && player.getOpenInventory().getTopInventory().getHolder(false) == old) {
            player.closeInventory();
        }
        view.render();
        if (view.current() && !view.form && !view.inventoryOpened) showInventory(view);
    }

    private void showInventory(PlayerView view) {
        var player = view.player;
        view.inventoryOpened = true;
        if (player.openInventory(view.inventory) == null) {
            if (view.current()) players.remove(player.getUniqueId());
            view.finish();
            return;
        }
        if (!view.current()) return;
        long period = view.menu.refreshTicks();
        if (period > 0) view.refresh = plugin.getServer().getScheduler().runTaskTimer(plugin, view::render, period, period);
    }

    private void dismiss(Player player) {
        Navigation navigation = players.remove(player.getUniqueId());
        if (navigation == null || navigation.current == null) return;
        PlayerView view = navigation.current;
        if (player.getOpenInventory().getTopInventory().getHolder(false) == view) player.closeInventory();
        view.finish();
    }

    /**
     * Routes clicks in menu inventories. Paper delivers clicks from spectator-mode players already
     * cancelled, so cancellation is not a reason to skip a menu this service owns: the click still runs its
     * handler and the item movement stays cancelled.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof PlayerView view)) return;
        event.setCancelled(true);
        if (!view.current() || event.getWhoClicked() != view.player) return;
        if (event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT) return;
        int slot = event.getRawSlot();
        Consumer<MenuView.Click> handler = view.clicks.get(slot);
        if (handler == null) return;
        Navigation navigation = players.get(view.player.getUniqueId());
        long now = System.nanoTime();
        if (navigation.lastClick != 0 && now - navigation.lastClick < cooldownNanos) return;
        navigation.lastClick = now;
        MenuView.Click click = new MenuView.Click(view.player, event.getClick(), slot);
        // Paper forbids changing the open inventory inside InventoryClickEvent.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!view.current()) return;
            try {
                if (clickSound != null) view.player.playSound(clickSound);
                handler.accept(click);
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.WARNING, "Nexus menu click failed", e);
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof PlayerView) event.setCancelled(true);
    }

    @EventHandler
    private void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof PlayerView view) || !view.current()) return;
        players.remove(view.player.getUniqueId());
        view.finish();
    }

    @EventHandler
    private void onQuit(PlayerQuitEvent event) {
        dismiss(event.getPlayer());
    }

    private static final class Navigation {
        private final Deque<Menu> history = new ArrayDeque<>();
        private PlayerView current;
        private long lastClick;
    }

    private final class PlayerView implements MenuView, InventoryHolder {
        private final Player player;
        private final Menu menu;
        private final Inventory inventory;
        private final Map<Integer, Consumer<Click>> clicks = new HashMap<>();
        private BukkitTask refresh;
        private boolean finished;
        private boolean form;
        private boolean formPending;
        private boolean inventoryOpened;

        private PlayerView(Player player, Menu menu) {
            this.player = player;
            this.menu = menu;
            form = menu.bedrockForm() && PlayerUi.isBedrock(player);
            inventory = plugin.getServer().createInventory(this, menu.rows() * 9, menu.title());
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }

        @Override
        public Player viewer() {
            return player;
        }

        @Override
        public void set(int slot, ItemStack icon, Consumer<Click> onClick) {
            if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Render menus on the Paper thread");
            if (!current()) return;
            inventory.setItem(slot, icon);
            if (onClick == null || icon == null || icon.isEmpty()) clicks.remove(slot);
            else clicks.put(slot, onClick);
        }

        @Override
        public void set(int slot, ItemStack icon) {
            set(slot, icon, null);
        }

        @Override
        public void clear() {
            if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Render menus on the Paper thread");
            if (!current()) return;
            inventory.clear();
            clicks.clear();
        }

        @Override
        public void refresh() {
            sync(this::render);
        }

        @Override
        public void close() {
            sync(() -> {
                if (current()) dismiss(player);
            });
        }

        private boolean current() {
            Navigation navigation = players.get(player.getUniqueId());
            return navigation != null && navigation.current == this;
        }

        private void render() {
            if (!current() || formPending) return;
            clear();
            try {
                menu.render(this);
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.WARNING, "Nexus menu render failed", e);
            }
            if (current() && form && menu.formReady()) {
                formPending = MenuForm.show(player, menu.title(), inventory, clicks.keySet(), this::formAnswer);
                if (!formPending) useInventory();
            }
        }

        private void formAnswer(int slot) {
            if (!current()) return;
            formPending = false;
            if (slot == MenuForm.UNAVAILABLE) {
                useInventory();
            } else if (slot < 0) {
                dismiss(player);
            } else {
                var handler = clicks.get(slot);
                if (handler == null) return;
                try {
                    if (clickSound != null) player.playSound(clickSound);
                    handler.accept(new Click(player, ClickType.LEFT, slot));
                } catch (RuntimeException e) {
                    plugin.getLogger().log(Level.WARNING, "Nexus form selection failed", e);
                    dismiss(player);
                }
            }
        }

        private void useInventory() {
            form = false;
            if (!inventoryOpened) showInventory(this);
        }

        private void finish() {
            if (finished) return;
            finished = true;
            if (refresh != null) refresh.cancel();
            clicks.clear();
            try {
                menu.onClose(player);
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.WARNING, "Nexus menu close hook failed", e);
            }
        }
    }
}
