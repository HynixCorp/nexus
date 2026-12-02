package us.jcedeno.nexus.murdermystery;

import java.util.stream.Collectors;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MansionPlanTest {
    @Test
    void smallestLayoutHasWalkableSpawnsGoldAndMatchedDoorHalves() {
        var plan = new MansionPlan(new MatchSettings.Mansion(80, 2, 10, 8, 3, 200));
        var blocks = plan.batches.stream().flatMap(batch -> batch.blocks().stream())
            .collect(Collectors.toMap(MansionPlan.Block::point, block -> block));
        assertThat(plan.spawns).doesNotHaveDuplicates().hasSizeGreaterThanOrEqualTo(32);
        assertThat(plan.gold).doesNotHaveDuplicates().isNotEmpty();
        for (var point : java.util.stream.Stream.concat(plan.spawns.stream(), plan.gold.stream()).toList()) {
            assertThat(blocks).doesNotContainKeys(point, above(point, 1)).containsKey(above(point, -1));
        }
        assertThat(blocks.values()).filteredOn(block -> block.material() == Material.SPRUCE_DOOR && !block.upperDoor())
            .isNotEmpty().allSatisfy(door -> {
                var upper = blocks.get(above(door.point(), 1));
                assertThat(upper.upperDoor()).isTrue();
                assertThat(upper.material()).isEqualTo(Material.SPRUCE_DOOR);
                assertThat(upper.doorFacing()).isEqualTo(door.doorFacing());
            });
    }

    private MansionPlan.Point above(MansionPlan.Point point, int distance) {
        return new MansionPlan.Point(point.x(), point.y() + distance, point.z());
    }
}
