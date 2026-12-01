package us.jcedeno.nexus.hungergames;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ArenaPlanTest {
    private Rules rules(Map<String, String> overrides) {
        try (var reader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream("/config.yml")),
                StandardCharsets.UTF_8)) {
            return Rules.load(YamlConfiguration.loadConfiguration(reader), overrides, 48);
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test void everySupportedRosterGetsDistinctEquidistantPedestals() {
        for (int count = 2; count <= 48; count++) {
            int radius = Math.max(16, count / 2);
            var seats = ArenaPlan.ring(count, radius);
            assertThat(seats).hasSize(count).doesNotHaveDuplicates();
            seats.forEach(p -> assertThat(Math.hypot(p.x(), p.z())).isCloseTo(radius, within(0.71)));
        }
    }

    @Test void sameSeedReplaysTerrainStructuresAndUnobstructedChestLocations() {
        var config = rules(Map.of("hungergames.seed", "-500", "hungergames.radius", "64", "hungergames.pedestals", "48"));
        var a = new ArenaPlan(config);
        var b = new ArenaPlan(config);
        Map<ArenaPlan.Tier, Integer> totals = new EnumMap<>(ArenaPlan.Tier.class);
        for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) {
            assertThat(a.height(x * 16, z * 16)).isEqualTo(b.height(x * 16, z * 16));
            var writes = a.writes(x, z);
            assertThat(writes).isEqualTo(b.writes(x, z));
            var blocks = new HashMap<ArenaPlan.Block, Material>();
            writes.forEach(w -> blocks.put(w.block(), w.type()));
            blocks.forEach((p, material) -> {
                if (material != Material.CHEST) return;
                assertThat(a.height(p.x(), p.z())).isLessThan(p.y());
                assertThat(blocks.get(new ArenaPlan.Block(p.x(), p.y() + 1, p.z()))).isNull();
                totals.merge(a.tier(p), 1, Integer::sum);
            });
        }
        assertThat(totals).containsEntry(ArenaPlan.Tier.OUTER, 2 * config.houses())
            .containsEntry(ArenaPlan.Tier.CENTER, 12).containsEntry(ArenaPlan.Tier.FEAST, 4);
    }

    @Test void validatesBoundsAndRespectsServerOverrides() {
        assertThat(rules(Map.of("hungergames.seed", "17", "hungergames.early-leave", "explode")).explosive()).isTrue();
        assertThatIllegalArgumentException().isThrownBy(() -> rules(Map.of("hungergames.chunks-per-batch", "0")));
    }
}
