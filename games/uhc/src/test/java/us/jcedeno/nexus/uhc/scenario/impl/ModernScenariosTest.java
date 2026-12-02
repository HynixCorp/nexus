package us.jcedeno.nexus.uhc.scenario.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

import java.util.Map;
import java.util.Random;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TrialSpawner;
import org.bukkit.block.Vault;
import org.bukkit.entity.EntityType;
import org.bukkit.loot.LootTable;
import org.bukkit.loot.LootTables;
import org.bukkit.spawner.TrialSpawnerConfiguration;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;
import us.jcedeno.nexus.uhc.scenario.UhcPlayerReadyEvent;

class ModernScenariosTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void convertsPearlPickupsAndBlocksHandCrafting() {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var player = paper.server().addPlayer();
            var context = mock(ScenarioContext.class);
            when(context.plugin()).thenReturn(plugin);
            when(context.playing(player)).thenReturn(true);
            var wind = new WindWalker();
            wind.enable(context);
            var pearls = player.getWorld().dropItem(player.getLocation(), ItemStack.of(Material.ENDER_PEARL, 3));
            wind.pickup(new EntityPickupItemEvent(player, pearls, 0));
            assertThat(pearls.getItemStack()).isEqualTo(ItemStack.of(Material.WIND_CHARGE, 3));
            wind.disable();

            var crafters = new CraftersBan();
            crafters.enable(context);
            crafters.ready(new UhcPlayerReadyEvent(context, player));
            assertThat(player.getInventory().contains(Material.CRAFTER)).isTrue();
            assertThat(player.getInventory().contains(Material.STONE_BUTTON, 2)).isTrue();
            var craft = mock(CraftItemEvent.class);
            when(craft.getWhoClicked()).thenReturn(player);
            crafters.craft(craft);
            verify(craft).setCancelled(true);
            crafters.disable();
        });
    }

    @Test void preparesASeededChamberInSeveralTicks() {
        var world = paper.server().addSimpleWorld("trial");
        var random = new Random(world.getSeed());
        int x = 2 + random.nextInt(3);
        int z = 2 + random.nextInt(3);
        world.getBlockAt(x + 2, 70, z + 2).setType(Material.GRASS_BLOCK);
        int roomY = 70 - 18 + 1;
        var spawner = mock(TrialSpawner.class);
        var normal = mock(TrialSpawnerConfiguration.class);
        when(spawner.getNormalConfiguration()).thenReturn(normal);
        when(spawner.getOminousConfiguration()).thenReturn(mock(TrialSpawnerConfiguration.class));
        var vault = mock(Vault.class);
        var seededWorld = mock(World.class, delegatesTo(world));
        var spawnerBlock = mock(Block.class, delegatesTo(world.getBlockAt(x + 4, roomY, z + 4)));
        var vaultBlock = mock(Block.class, delegatesTo(world.getBlockAt(x + 6, roomY, z + 6)));
        org.mockito.Mockito.doReturn(spawner).when(spawnerBlock).getState();
        org.mockito.Mockito.doReturn(vault).when(vaultBlock).getState();
        org.mockito.Mockito.doReturn(spawnerBlock).when(seededWorld).getBlockAt(x + 4, roomY, z + 4);
        org.mockito.Mockito.doReturn(vaultBlock).when(seededWorld).getBlockAt(x + 6, roomY, z + 6);
        var center = new Location(seededWorld, 0.5, 71, 0.5);
        var rule = new TrialRun();
        var ladder = Material.LADDER.createBlockData();
        var rewards = mock(LootTable.class);
        // MockBukkit has no directional ladder state. Real Paper uses the east-facing state.
        try (var bukkit = mockStatic(Bukkit.class, CALLS_REAL_METHODS)) {
            bukkit.when(() -> Bukkit.createBlockData(Material.LADDER, "[facing=east]")).thenReturn(ladder);
            bukkit.when(() -> Bukkit.getLootTable(LootTables.TRIAL_CHAMBER_KEY.getKey())).thenReturn(rewards);
            bukkit.when(() -> Bukkit.getLootTable(LootTables.TRIAL_CHAMBERS_REWARD.getKey())).thenReturn(rewards);
            assertThat(rule.prepare(center)).isFalse();
            for (int i = 0; i < 5; i++) assertThat(rule.prepare(center)).isFalse();
            assertThat(rule.prepare(center)).isTrue();
        }
        assertThat(world.getBlockAt(x + 4, roomY, z + 4).getType()).isEqualTo(Material.TRIAL_SPAWNER);
        assertThat(world.getBlockAt(x + 6, roomY, z + 6).getType()).isEqualTo(Material.VAULT);
        verify(normal).setSpawnedType(EntityType.BREEZE);
        verify(vault).setKeyItem(ItemStack.of(Material.TRIAL_KEY));
        assertThat(world.getBlockAt(x + 2, 70, z + 2).getType()).isEqualTo(Material.LADDER);
    }

    @Test void modernQueueEnablesTheBundledScenariosButAllowsAnExplicitOverride() {
        assertThat(SettingsFixtures.rules(Map.of("game.mode", "modern")).value(Rule.SCENARIOS))
            .isEqualTo("windwalker,trialrun,craftersban");
        assertThat(SettingsFixtures.rules(Map.of("game.mode", "modern", "uhc.scenarios", "cutclean")).value(Rule.SCENARIOS))
            .isEqualTo("cutclean");
    }
}
