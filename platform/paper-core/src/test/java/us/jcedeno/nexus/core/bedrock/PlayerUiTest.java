package us.jcedeno.nexus.core.bedrock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockbukkit.mockbukkit.MockBukkit;
import us.jcedeno.nexus.core.gui.InventoryMenus;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.testing.PaperExtension;

class PlayerUiTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test
    void unverifiedPlayersUseChestMenu() {
        var player = paper.server().addPlayer();
        var plugin = MockBukkit.createMockPlugin();
        try (var ui = new PlayerUi(plugin); var menus = new InventoryMenus(plugin, 0, null)) {
            assertThat(paper.server().getServicesManager().load(PlayerUi.class)).isSameAs(ui);
            assertThat(PlayerUi.isBedrock(player)).isFalse();
            assertThat(PlayerUi.showForm(player, Component.text("Confirm"), List.of(),
                List.of(Component.text("Buy")), result -> { throw new AssertionError("Unexpected form reply"); })).isFalse();

            menus.open(player, new Menu(Component.text("Choices"), 1) {
                @Override public boolean bedrockForm() { return true; }

                @Override protected void render(MenuView view) {
                    view.set(0, ItemStack.of(Material.EMERALD), ignored -> {});
                }
            });
            assertThat(player.getOpenInventory().getTopInventory().getItem(0).getType()).isEqualTo(Material.EMERALD);
        }
    }

    @Test
    void repliesAreBoundToTheLatestPromptAndConsumedOnlyOnce() {
        var player = mock(Player.class);
        when(player.isOnline()).thenReturn(true);
        var plugin = MockBukkit.createMockPlugin();
        var packet = new AtomicReference<byte[]>();
        doAnswer(invocation -> {
            packet.set(invocation.getArgument(2));
            return null;
        }).when(player).sendPluginMessage(eq(plugin), eq(PlayerUi.CHANNEL), any(byte[].class));
        try (var ui = new PlayerUi(plugin)) {
            ui.onPluginMessageReceived(PlayerUi.CHANNEL, player, new byte[]{3});
            assertThat(PlayerUi.isBedrock(player)).isTrue();
            var title = Component.text("Purchase");
            List<Component> buttons = List.of(Component.text("Buy"), Component.text("Back"));
            var calls = new AtomicInteger();
            var selection = new AtomicReference<Integer>();
            assertThat(PlayerUi.showForm(player, title, List.of(), buttons, ignored -> calls.incrementAndGet())).isTrue();
            byte[] first = packet.get();
            assertThat(PlayerUi.showForm(player, title, List.of(), buttons, result -> {
                calls.incrementAndGet();
                selection.set(result);
            })).isTrue();
            byte[] second = packet.get();

            ui.onPluginMessageReceived(PlayerUi.CHANNEL, player, reply(first, 0));
            ui.onPluginMessageReceived(PlayerUi.CHANNEL, player, reply(second, 1));
            ui.onPluginMessageReceived(PlayerUi.CHANNEL, player, reply(second, 0));
            assertThat(calls).hasValue(0);
            paper.server().getScheduler().performOneTick();
            assertThat(calls).hasValue(1);
            assertThat(selection.get()).isEqualTo(1);
        }
    }

    private static byte[] reply(byte[] request, int selection) {
        return ByteBuffer.allocate(21).put((byte) 2).put(request, 1, 16).putInt(selection).array();
    }
}
