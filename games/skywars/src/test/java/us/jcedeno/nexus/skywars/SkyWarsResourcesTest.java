package us.jcedeno.nexus.skywars;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.skywars.SkyWarsSettings.LootMode;
import us.jcedeno.nexus.skywars.SkyWarsSettings.Mode;

class SkyWarsResourcesTest {
    @Test
    void packagedPaperDescriptorLoadsAsYaml() throws Exception {
        var descriptor = resource("paper-plugin.yml");
        assertThat(descriptor.getString("name")).isEqualTo("NexusSkyWars");
        assertThat(descriptor.getString("api-version")).isEqualTo("26.3");
        assertThat(descriptor.getBoolean("dependencies.server.NexusCore.required")).isTrue();
    }

    @Test
    void selectsConfiguredModeLootAndSeedAndAppliesCapacity() throws Exception {
        var settings = SkyWarsSettings.load(resource("config.yml"), Map.of(
            "game.mode", "duos", "skywars.seed", "-9223372036854775808", "skywars.loot-mode", "insane"), 14);
        assertThat(settings.mode()).isEqualTo(Mode.DOUBLES);
        assertThat(settings.arena().spawnCount()).isEqualTo(8);
        assertThat(settings.capacity()).isEqualTo(14);
        assertThat(settings.lootMode()).isEqualTo(LootMode.INSANE);
        assertThat(settings.seed()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void rejectsAStartThresholdAboveCapacity() throws Exception {
        var defaults = resource("config.yml");
        assertThatThrownBy(() -> SkyWarsSettings.load(defaults, Map.of("skywars.min-players.solo", "7"), 6))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("skywars.min-players.solo");
    }

    @Test
    void modernQueuesAreOptInAndKeepSoloTeamSizing() throws Exception {
        var config = resource("config.yml");
        var classic = SkyWarsSettings.load(config, Map.of(), 12);
        assertThat(classic.lootMode()).isEqualTo(LootMode.NORMAL);
        assertThat(classic.vaults()).isFalse();
        assertThat(classic.rockets()).isZero();

        var insane = SkyWarsSettings.load(config, Map.of("game.mode", "insane"), 12);
        assertThat(insane.lootMode()).isEqualTo(LootMode.INSANE);
        var vault = SkyWarsSettings.load(config, Map.of("game.mode", "vault"), 12);
        assertThat(vault.vaults()).isTrue();
        var vaultDoubles = SkyWarsSettings.load(config, Map.of("game.mode", "doubles", "skywars.vault", "true"), 12);
        assertThat(vaultDoubles.mode()).isEqualTo(Mode.DOUBLES);
        assertThat(vaultDoubles.vaults()).isTrue();
        var elytra = SkyWarsSettings.load(config, Map.of("game.mode", "elytra-start"), 12);
        assertThat(elytra.mode()).isEqualTo(Mode.SOLO);
        assertThat(elytra.rockets()).isPositive();
        assertThat(elytra.cageRise()).isPositive();
    }

    private YamlConfiguration resource(String name) throws Exception {
        var yaml = new YamlConfiguration();
        try (var input = getClass().getResourceAsStream("/" + name);
             var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            yaml.load(reader);
        }
        return yaml;
    }
}
