package us.jcedeno.nexus.races;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.races.RaceCourse.Tile;
import us.jcedeno.nexus.races.RaceCourse.Trap;
import us.jcedeno.nexus.races.RaceCourse.TrapKind;
import us.jcedeno.nexus.races.RaceRound.Progress;
import us.jcedeno.nexus.testing.PaperExtension;

class RaceRulesTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test
    void boatRequiresEveryGateForEachLapAndPreservesFinishOrder() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        var race = new RaceRound(List.of(first, second), Set.of(), 4, 2, 0, 100);
        assertThat(race.pass(first, 3, 1, 200, 15)).isEqualTo(Progress.IGNORED);
        for (UUID player : List.of(first, second)) {
            for (int lap = 1; lap <= 2; lap++) {
                for (int gate = 0; gate < 3; gate++) {
                    assertThat(race.pass(player, gate, 60, 1100, 15)).isEqualTo(Progress.CHECKPOINT);
                    assertThat(race.pass(player, gate, 60, 1100, 15)).isEqualTo(Progress.IGNORED);
                }
                assertThat(race.pass(player, 3, 60, 1200, 15)).isEqualTo(lap == 1 ? Progress.LAP : Progress.FINISH);
            }
        }
        assertThat(race.order()).containsExactly(new RaceRound.Finish(first, 1, 1200), new RaceRound.Finish(second, 2, 1200));
        assertThat(race.remaining(60)).isEqualTo(15);
        assertThat(race.hasRunners()).isFalse();
    }

    @Test
    void onlyALiveTrapperCanFireAndLavaRestoresBeforeRearming() {
        UUID runner = UUID.randomUUID();
        UUID trapper = UUID.randomUUID();
        Tile button = new Tile(6, 81, 6);
        var world = mock(World.class);
        var lavaCell = mock(Block.class);
        when(world.getBlockAt(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.eq(80),
            org.mockito.ArgumentMatchers.anyInt())).thenReturn(lavaCell);
        var settings = new RaceSettings.Deathrun(1, 1, 1, 20, 5, 10, 1, 1);
        var controller = new RaceTraps(world, List.of(new Trap(TrapKind.LAVA, button, 6)), settings);
        var race = new RaceRound(List.of(runner, trapper), Set.of(trapper), 1, 1, 1, 90);
        assertThat(controller.activate(button, runner, 2, race, List.of())).isFalse();
        assertThat(controller.activate(new Tile(0, 80, 0), trapper, 2, race, List.of())).isFalse();
        assertThat(controller.activate(button, trapper, 2, race, List.of())).isTrue();
        assertThat(controller.activate(button, trapper, 3, race, List.of())).isFalse();
        var at = new Location(world, 0.5, 80.9, 6.5);
        assertThat(controller.lavaOwner(at, 3)).isEqualTo(trapper);
        controller.tick(7);
        assertThat(controller.lavaOwner(at, 7)).isNull();
        verify(lavaCell, org.mockito.Mockito.times(15)).setType(Material.MAGMA_BLOCK, false);
        assertThat(controller.activate(button, trapper, 11, race, List.of())).isFalse();
        controller.tick(12);
        assertThat(controller.activate(button, trapper, 12, race, List.of())).isTrue();
        race.entry(trapper).lost = true;
        controller.reset();
        assertThat(controller.activate(button, trapper, 30, race, List.of())).isFalse();
    }
}
