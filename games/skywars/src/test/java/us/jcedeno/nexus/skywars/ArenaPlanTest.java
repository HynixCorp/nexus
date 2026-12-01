package us.jcedeno.nexus.skywars;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Collectors;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.world.IslandLayout.Tier;
import us.jcedeno.nexus.game.world.IslandLayout;
import us.jcedeno.nexus.skywars.ArenaPlan.Placement;
import us.jcedeno.nexus.skywars.ArenaPlan.Position;

class ArenaPlanTest {
    @Test
    void threeChestsAndOneHollowCagePerSpawnAndSupportedCenterChests() {
        var plan = new ArenaPlan(99, new SkyWarsSettings.Arena(8, 80, 7, 4, 12, 4, 7, 1400));
        assertThat(plan.chests.values().stream().filter(tier -> tier == Tier.SPAWN).count()).isEqualTo(24);
        assertThat(plan.chests.values().stream().filter(tier -> tier == Tier.SIDE).count()).isEqualTo(4);
        assertThat(plan.chests.values().stream().filter(tier -> tier == Tier.CENTER).count()).isEqualTo(4);
        var placed = plan.batches.stream().flatMap(batch -> batch.blocks().stream())
            .collect(Collectors.toMap(Placement::position, Placement::material));
        for (var island : plan.layout.spawns()) {
            assertThat(placed.get(new Position(island.x(), 83, island.z()))).isEqualTo(Material.GLASS);
            assertThat(placed.get(new Position(island.x(), 84, island.z()))).isNull();
            assertThat(placed.get(new Position(island.x(), 87, island.z()))).isEqualTo(Material.GLASS);
        }
        for (var position : plan.chests.keySet()) {
            assertThat(placed.get(position)).isEqualTo(Material.CHEST);
            assertThat(placed).containsKey(new Position(position.x(), position.y() - 1, position.z()));
            assertThat(placed).doesNotContainKey(new Position(position.x(), position.y() + 1, position.z()));
        }
    }
}
