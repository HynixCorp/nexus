package us.jcedeno.nexus.meetup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.kit.KitRoller;

class MeetupResourcesTest {
    @Test
    void paperDescriptorLoadsAndRequiresNexusCore() throws Exception {
        var descriptor = resource("paper-plugin.yml");
        assertThat(descriptor.getString("main")).isEqualTo("us.jcedeno.nexus.meetup.MeetupPlugin");
        assertThat(descriptor.getBoolean("dependencies.server.NexusCore.required")).isTrue();
    }

    @Test
    void bundledDefaultsLoadAndInstanceOverridesWin() throws Exception {
        var yaml = resource("config.yml");
        var defaults = MeetupSettings.read(yaml, Map.of());
        var custom = MeetupSettings.read(yaml, Map.of("meetup.border-radius", "100", "meetup.reroll", "false"));

        assertThat(defaults.border().startRadius()).isEqualTo(125);
        assertThat(defaults.reroll()).isTrue();
        assertThat(defaults.pool()).hasSize(8);
        assertThat(custom.border().startRadius()).isEqualTo(100);
        assertThat(custom.reroll()).isFalse();
    }

    @Test
    void shippedKitTableHasReachableVariedRollsAtTheExactBudget() throws Exception {
        var yaml = resource("kits.yml");
        var groups = List.of("helmet", "chestplate", "leggings", "boots", "sword", "bow").stream()
            .map(key -> yaml.getMapList(key).stream()
                .map(item -> new KitRoller.Choice<>(item.toString(), (int) item.get("points"), (int) item.get("weight")))
                .toList()).toList();
        int budget = yaml.getInt("budget");
        var roller = new KitRoller<>(groups, budget);
        var first = roller.roll(new Random(15));

        assertThat(first).isNotEqualTo(roller.roll(new Random(31)));
        assertThat(first.stream().mapToInt(KitRoller.Choice::points).sum()).isEqualTo(budget);
    }

    private static YamlConfiguration resource(String path) throws Exception {
        var yaml = new YamlConfiguration();
        try (var resource = MeetupResourcesTest.class.getResourceAsStream("/" + path)) {
            assertThat(resource).as(path).isNotNull();
            yaml.load(new InputStreamReader(resource, StandardCharsets.UTF_8));
        }
        return yaml;
    }
}
