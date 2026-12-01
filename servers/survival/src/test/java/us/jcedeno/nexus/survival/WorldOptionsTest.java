package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class WorldOptionsTest {
    @Test void worldChangesApplyAcrossLoadedDimensionsAndReadLiveValues() {
        var plugin = mock(SurvivalPlugin.class);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        var options = new WorldOptions(plugin);
        var overworld = mock(World.class);
        var nether = mock(World.class);
        var firstBorder = mock(WorldBorder.class);
        var secondBorder = mock(WorldBorder.class);
        when(overworld.getWorldBorder()).thenReturn(firstBorder);
        when(nether.getWorldBorder()).thenReturn(secondBorder);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getWorlds).thenReturn(List.of(overworld, nether));
            options.set("difficulty", "hard");
            verify(overworld).setDifficulty(Difficulty.HARD);
            verify(nether).setDifficulty(Difficulty.HARD);
            options.set("border", "512");
            verify(firstBorder).setSize(512);
            verify(secondBorder).setSize(512);
            when(firstBorder.getSize()).thenReturn(256.0);
            assertThat(options.value("border")).isEqualTo("256");
            options.set("whitelist", "true");
            bukkit.verify(() -> Bukkit.setWhitelist(true));
        }
    }

    @Test void localSafetyChangesSurviveConfigReload() {
        var plugin = mock(SurvivalPlugin.class);
        var config = new YamlConfiguration();
        when(plugin.getConfig()).thenReturn(config);
        var options = new WorldOptions(plugin);
        options.set("spawn", "0");
        options.set("chat-filter", "true");
        assertThat(config.getInt("world.spawn", -1)).isZero();
        assertThat(new WorldOptions(plugin).filterEnabled).isTrue();
        verify(plugin, times(2)).persist();
    }
}
