package us.jcedeno.nexus.game.loot;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.*;
import org.bukkit.plugin.*;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.event.ChestRefillEvent;
import us.jcedeno.nexus.game.world.Cuboid;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChestFillerTest {
    @Test void openedOnlyPassRestocksJustTheOpenedChestAndClearsItsMarker() {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var events = mock(PluginManager.class);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getPluginManager).thenReturn(events);
            var world = mock(World.class);
            var chunk = mock(Chunk.class);
            when(world.getChunkAtAsync(0, 0)).thenReturn(CompletableFuture.completedFuture(chunk));
            var opened = mock(Chest.class);
            var other = mock(Chest.class);
            var inventory = mock(Inventory.class);
            when(opened.getLocation()).thenReturn(new Location(world, 2, 40, 2));
            when(other.getLocation()).thenReturn(new Location(world, 4, 40, 2));
            when(opened.getBlockInventory()).thenReturn(inventory);
            when(inventory.getSize()).thenReturn(27);
            when(chunk.getTileEntities(false)).thenReturn(new BlockState[] {opened, other});
            var open = mock(InventoryOpenEvent.class);
            when(open.getInventory()).thenReturn(inventory);
            when(inventory.getHolder(false)).thenReturn(opened);
            var rng = new Random(17);
            var loot = mock(LootTable.class);
            var stack = mock(ItemStack.class);
            when(loot.roll("common", rng)).thenReturn(List.of(stack));

            var filler = new ChestFiller(mock(Plugin.class), new Cuboid(world, 0, 30, 0, 15, 60, 15), loot, rng);
            filler.onOpen(open);
            assertThat(filler.wasOpened(opened.getLocation())).isTrue();
            assertThat(filler.refill("common", true, 1).join()).isEqualTo(1);
            verify(inventory).clear();
            verify(inventory).setItem(anyInt(), same(stack));
            verify(other, never()).getBlockInventory();
            assertThat(filler.wasOpened(opened.getLocation())).isFalse();
            assertThat(filler.refill("common", true, 1).join()).isZero();
            verify(events, times(2)).callEvent(any(ChestRefillEvent.class));
            filler.close();
        }
    }
}
