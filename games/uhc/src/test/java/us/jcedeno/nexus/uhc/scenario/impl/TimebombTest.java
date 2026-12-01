package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.Assertions;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class TimebombTest {
    @Test void onlyTransferredItemsAreRemovedFromNormalDeathDrops() {
        Inventory chest = mock(Inventory.class);
        ItemStack first = mock(ItemStack.class);
        ItemStack second = mock(ItemStack.class);
        ItemStack third = mock(ItemStack.class);
        ItemStack firstCopy = mock(ItemStack.class);
        ItemStack secondCopy = mock(ItemStack.class);
        ItemStack remainder = mock(ItemStack.class);
        when(first.clone()).thenReturn(firstCopy);
        when(second.clone()).thenReturn(secondCopy);
        when(chest.addItem(firstCopy)).thenReturn(new HashMap<>());
        when(chest.addItem(secondCopy)).thenReturn(new HashMap<>(Map.of(0, remainder)));
        var drops = new ArrayList<>(List.of(first, second, third));

        Timebomb.transfer(drops, chest);

        Assertions.assertThat(drops).containsExactly(remainder, third);
        verify(third, never()).clone();
    }
}
