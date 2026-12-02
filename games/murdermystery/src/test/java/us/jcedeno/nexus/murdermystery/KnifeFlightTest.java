package us.jcedeno.nexus.murdermystery;

import java.util.function.Predicate;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnifeFlightTest {
    @Test
    void aWallShortensTheSegmentAndWinsATiedImpact() {
        var world = mock(World.class);
        var victim = mock(Player.class);
        var origin = new Location(world, 0, 81, 0);
        var impact = new Vector(0, 81, 2);
        Predicate<org.bukkit.entity.Entity> filter = entity -> entity == victim;
        when(world.rayTraceBlocks(eq(origin), any(), eq(4.0), eq(FluidCollisionMode.NEVER), eq(true)))
            .thenReturn(new RayTraceResult(impact));
        when(world.rayTraceEntities(eq(origin), any(), eq(2.0), eq(filter)))
            .thenReturn(new RayTraceResult(impact, victim));

        var hit = new KnifeFlight(origin, 4, 10).advance(filter);
        assertThat(hit.finished()).isTrue();
        assertThat(hit.victim()).isNull();
        assertThat(hit.end().getZ()).isEqualTo(2);
    }

    @Test
    void movementSweepsTheWholeStepAndNeverExceedsTheRange() {
        var world = mock(World.class);
        var origin = new Location(world, 0, 81, 0);
        Predicate<org.bukkit.entity.Entity> filter = entity -> true;
        var knife = new KnifeFlight(origin, 3, 5);
        var first = knife.advance(filter);
        assertThat(first.finished()).isFalse();
        assertThat(first.end().getZ()).isEqualTo(3);
        var second = knife.advance(filter);
        assertThat(second.finished()).isTrue();
        assertThat(second.end().getZ()).isEqualTo(5);
        verify(world).rayTraceEntities(eq(first.end()), any(), eq(2.0), eq(filter));
    }

    @Test
    void aLivingPlayerInFrontOfTheWallTakesTheHit() {
        var world = mock(World.class);
        var victim = mock(Player.class);
        var origin = new Location(world, 0, 81, 0);
        when(world.rayTraceBlocks(eq(origin), any(), eq(4.0), eq(FluidCollisionMode.NEVER), eq(true)))
            .thenReturn(new RayTraceResult(new Vector(0, 81, 3)));
        when(world.rayTraceEntities(eq(origin), any(), eq(3.0), any()))
            .thenReturn(new RayTraceResult(new Vector(0, 81, 2), victim));

        var hit = new KnifeFlight(origin, 4, 10).advance(entity -> entity == victim);
        assertThat(hit.finished()).isTrue();
        assertThat(hit.victim()).isSameAs(victim);
        assertThat(hit.end().getZ()).isEqualTo(2);
    }
}
