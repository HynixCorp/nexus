package us.jcedeno.nexus.hungergames;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ResourcesTest {
    private YamlConfiguration read(String path) throws Exception {
        try (var reader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream(path)),
                StandardCharsets.UTF_8)) {
            var yaml = new YamlConfiguration();
            yaml.load(reader);
            return yaml;
        }
    }

    @Test void packagedResourcesIncludeAllPhaseLabelsAndTheCoreDependency() throws Exception {
        var plugin = read("/paper-plugin.yml");
        assertThat(plugin.getString("main")).isEqualTo(HungerGamesPlugin.class.getName());
        assertThat(plugin.getBoolean("dependencies.server.NexusCore.join-classpath")).isTrue();
        var lang = read("/lang/en_US.yml");
        for (var phase : Match.Stage.values()) assertThat(lang.getString("hg.phase." + phase.id())).isNotBlank();
        assertThat(lang.getString("hg.phase.ending")).isNotBlank();
    }

    @Test void theModernLootSetAddsSupplySitesAndOptionalFinaleGear() throws Exception {
        var config = read("/config.yml");
        assertThat(Rules.load(config, Map.of(), 24).modern()).isNull();
        var rules = Rules.load(config, Map.of("game.mode", "modern"), 24);
        assertThat(rules.modern().finaleMace()).isTrue();
        assertThat(new ArenaPlan(rules).supplySites).hasSize(rules.modern().dropCount());
        var yaml = read("/loot-modern.yml");
        assertThat(yaml.getMapList("center.items")).extracting(row -> String.valueOf(row.get("material")))
            .contains("crossbow", "wind_charge");
        assertThat(yaml.getMapList("feast.items")).anySatisfy(row -> assertThat(row.get("trim")).isNotNull());
    }

    @Test void everyDefaultParcelIsPurchasableAndEveryLootTierHasItems() throws Exception {
        var yaml = read("/loot.yml");
        int cap = read("/config.yml").getInt("hungergames.sponsor.point-cap");
        assertThat(yaml.getMapList("sponsors")).isNotEmpty().allSatisfy(parcel -> {
            assertThat((int)parcel.get("price")).isBetween(1, cap);
            assertThat((int)parcel.get("amount")).isPositive();
        });
        for (var tier : ArenaPlan.Tier.values()) {
            String path = tier.name().toLowerCase(Locale.ROOT);
            assertThat(yaml.getIntegerList(path + ".rolls")).hasSize(2);
            assertThat(yaml.getMapList(path + ".items")).isNotEmpty().allSatisfy(item -> {
                assertThat((int)item.get("weight")).isPositive();
                assertThat(Material.valueOf(((String)item.get("material")).toUpperCase(Locale.ROOT))).isNotEqualTo(Material.AIR);
            });
        }
    }
}
