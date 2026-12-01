package us.jcedeno.nexus.core.gui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class InventoryMenusTest {
    private final Player player = mock(Player.class);
    private final InventoryView openView = mock(InventoryView.class);
    private final AtomicReference<Inventory> top = new AtomicReference<>();
    private final Queue<Runnable> nextTick = new ArrayDeque<>();
    private MockedStatic<Bukkit> bukkit;
    private InventoryMenus menus;

    @BeforeEach
    void setUp() {
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        Plugin plugin = mock(Plugin.class);
        Server server = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        when(server.getScheduler()).thenReturn(scheduler);
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            nextTick.add(call.getArgument(1, Runnable.class));
            return null;
        });
        when(server.createInventory(any(InventoryHolder.class), anyInt(), any(Component.class))).thenAnswer(call -> {
            Inventory inventory = mock(Inventory.class);
            when(inventory.getHolder(false)).thenReturn(call.getArgument(0, InventoryHolder.class));
            return inventory;
        });
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.isOnline()).thenReturn(true);
        when(player.getOpenInventory()).thenReturn(openView);
        when(openView.getTopInventory()).thenAnswer(ignored -> top.get());
        when(player.openInventory(any(Inventory.class))).thenAnswer(call -> {
            top.set(call.getArgument(0, Inventory.class));
            return openView;
        });
        menus = new InventoryMenus(plugin, 500, null);
    }

    @AfterEach
    void tearDown() {
        try {
            if (menus != null) menus.close();
        } finally {
            bukkit.close();
        }
    }

    @Test
    void cancelsTransferActionsAndAppliesClickCooldown() {
        var calls = new AtomicInteger();
        menus.open(player, new Menu(Component.text("Actions"), 1) {
            @Override
            protected void render(MenuView view) {
                view.set(0, stack(Material.STONE), click -> calls.incrementAndGet());
            }
        });
        click(0, ClickType.NUMBER_KEY);
        click(9, ClickType.SHIFT_LEFT);
        click(0, ClickType.DOUBLE_CLICK);
        var drag = mock(InventoryDragEvent.class);
        when(drag.getView()).thenReturn(openView);
        menus.onDrag(drag);
        verify(drag).setCancelled(true);

        click(0, ClickType.LEFT);
        click(0, ClickType.RIGHT);
        assertThat(calls).hasValue(0);
        assertThat(nextTick).hasSize(1);
        nextTick.remove().run();
        assertThat(calls).hasValue(1);
    }

    @Test
    void goesBackAndClosesEachRenderedViewOnce() {
        var closed = new AtomicInteger();
        var root = menu(Material.STONE, closed);
        var child = menu(Material.DIAMOND, closed);
        menus.open(player, root);
        Inventory first = top.get();
        menus.open(player, child);
        assertThat(closed).hasValue(1);
        Inventory second = top.get();
        assertThat(second).isNotSameAs(first);
        menus.back(player);
        assertThat(closed).hasValue(2);
        assertThat(top.get()).isNotSameAs(second);
        verify(top.get()).setItem(eq(0), org.mockito.ArgumentMatchers.argThat(item -> item.getType() == Material.STONE));
        menus.closeAll();
        assertThat(closed).hasValue(3);
    }

    @Test
    void handlesClicksThatPaperCancelledForSpectators() throws ReflectiveOperationException {
        var calls = new AtomicInteger();
        menus.open(player, new Menu(Component.text("Host"), 1) {
            @Override
            protected void render(MenuView view) {
                view.set(0, stack(Material.STONE), click -> calls.incrementAndGet());
            }
        });
        var event = mock(InventoryClickEvent.class);
        when(event.isCancelled()).thenReturn(true);
        when(event.getView()).thenReturn(openView);
        when(event.getWhoClicked()).thenReturn(player);
        when(event.getClick()).thenReturn(ClickType.LEFT);
        when(event.getRawSlot()).thenReturn(0);
        menus.onClick(event);
        verify(event).setCancelled(true);
        nextTick.remove().run();
        assertThat(calls).hasValue(1);
        // Bukkit skips listeners that ignore cancelled events, so the handler must accept them.
        for (String name : new String[] {"onClick", "onDrag"}) {
            var type = name.equals("onClick") ? InventoryClickEvent.class : InventoryDragEvent.class;
            var handler = InventoryMenus.class.getDeclaredMethod(name, type).getAnnotation(EventHandler.class);
            assertThat(handler.ignoreCancelled()).as(name).isFalse();
        }
    }

    private void click(int slot, ClickType type) {
        var event = mock(InventoryClickEvent.class);
        when(event.getView()).thenReturn(openView);
        when(event.getWhoClicked()).thenReturn(player);
        when(event.getClick()).thenReturn(type);
        when(event.getRawSlot()).thenReturn(slot);
        menus.onClick(event);
        verify(event).setCancelled(true);
    }

    private static Menu menu(Material material, AtomicInteger closed) {
        return new Menu(Component.text(material.name()), 1) {
            @Override
            protected void render(MenuView view) {
                view.set(0, stack(material));
            }

            @Override
            protected void onClose(Player player) {
                closed.incrementAndGet();
            }
        };
    }

    private static ItemStack stack(Material material) {
        var item = mock(ItemStack.class);
        when(item.getType()).thenReturn(material);
        return item;
    }
}
