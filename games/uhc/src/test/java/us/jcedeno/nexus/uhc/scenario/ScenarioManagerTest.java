package us.jcedeno.nexus.uhc.scenario;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.*;

import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class ScenarioManagerTest {
    private final ScenarioContext context = mock(ScenarioContext.class);
    private MockedStatic<Bukkit> bukkit;
    private ScenarioManager scenarios;

    @BeforeEach void create() {
        var plugin = mock(Plugin.class);
        var server = mock(Server.class);
        var scheduler = mock(BukkitScheduler.class);
        when(plugin.getName()).thenReturn("NexusUHC");
        when(plugin.namespace()).thenReturn("nexusuhc");
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("ScenarioManagerTest"));
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong())).thenReturn(mock(BukkitTask.class));
        when(context.plugin()).thenReturn(plugin);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(java.util.List.of());
        scenarios = new ScenarioManager(context);
    }

    @AfterEach void close() {
        scenarios.close();
        bukkit.close();
    }

    @Test void packEnablesItsRulesButKeepsTheHostSelectionCompact() {
        scenarios.select("uhcrun, noclean");

        assertThat(scenarios.selection()).isEqualTo("uhcrun,noclean");
        assertThat(scenarios.enabled("cutclean")).isTrue();
        assertThat(scenarios.enabled("timber")).isTrue();
        assertThat(scenarios.enabledCount()).isEqualTo(6);

        assertThat(scenarios.toggle("uhcrun")).isFalse();
        assertThat(scenarios.selection()).isEqualTo("noclean");
        assertThat(scenarios.enabled("cutclean")).isFalse();
        assertThat(scenarios.enabledCount()).isEqualTo(1);
    }

    @Test void includedRulesCannotBeToggledAndExplicitOnesSurviveThePack() {
        scenarios.select("cutclean,uhcrun");

        assertThatIllegalArgumentException().isThrownBy(() -> scenarios.toggle("timber"))
                .withMessageContaining("included");
        scenarios.toggle("uhcrun");
        assertThat(scenarios.enabled("cutclean")).isTrue();
        assertThat(scenarios.enabled("timber")).isFalse();
    }

    @Test void conflictWithAnIncludedRuleRejectsTheWholeSelection() {
        scenarios.select("noclean");
        var conflict = scenarios.find("hasteyboys").orElseThrow().incompatibleWith().stream().findFirst();
        org.junit.jupiter.api.Assumptions.assumeTrue(conflict.isPresent());

        assertThatIllegalArgumentException().isThrownBy(() -> scenarios.select("uhcrun," + conflict.orElseThrow()));
        assertThat(scenarios.selection()).isEqualTo("noclean");
        assertThat(scenarios.enabledCount()).isEqualTo(1);
    }
}
