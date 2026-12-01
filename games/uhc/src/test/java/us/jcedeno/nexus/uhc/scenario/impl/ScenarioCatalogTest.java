package us.jcedeno.nexus.uhc.scenario.impl;

import org.assertj.core.api.Assertions;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import us.jcedeno.nexus.uhc.scenario.Scenario;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;

class ScenarioCatalogTest {
    @Test void catalogIsFreshAndAllConflictsAndResourcesResolve() {
        var first = BuiltinScenarios.all();
        var second = BuiltinScenarios.all();
        var ids = first.stream().map(Scenario::id).toList();
        Assertions.assertThat(ids).hasSizeGreaterThan(40).doesNotHaveDuplicates();
        for (int i = 0; i < first.size(); i++) {
            Scenario rule = first.get(i);
            Assertions.assertThat(second.get(i)).isNotSameAs(rule);
            Assertions.assertThat(rule.id()).matches("[a-z0-9]+");
            Assertions.assertThat(rule.icon()).isNotNull().isNotEqualTo(Material.AIR);
            Assertions.assertThat(rule.description()).isNotEmpty();
            Assertions.assertThat(getClass().getResource("/scenarios/" + rule.id() + ".yml")).isNotNull();
            for (String conflict : rule.incompatibleWith()) {
                Assertions.assertThat(ids).contains(conflict);
                Assertions.assertThat(first.get(ids.indexOf(conflict)).incompatibleWith()).contains(rule.id());
            }
        }
    }

    @Test void enablingAgainReadsTheCurrentHostOverrideAndClampsItsValue() {
        var plugin = Mockito.mock(Plugin.class);
        var config = new YamlConfiguration();
        Mockito.when(plugin.getConfig()).thenReturn(config);
        Mockito.when(plugin.getResource("scenarios/noclean.yml")).thenAnswer(call ->
                getClass().getResourceAsStream("/scenarios/noclean.yml"));
        var context = Mockito.mock(ScenarioContext.class);
        Mockito.when(context.plugin()).thenReturn(plugin);
        var rule = new NoClean();
        rule.enable(context);
        Assertions.assertThat(rule.integer("seconds", -1, 0, 300)).isEqualTo(20);
        rule.disable();
        config.set("scenario-options.noclean.seconds", 500);
        rule.enable(context);
        Assertions.assertThat(rule.integer("seconds", -1, 0, 300)).isEqualTo(300);
        rule.disable();
    }
}
