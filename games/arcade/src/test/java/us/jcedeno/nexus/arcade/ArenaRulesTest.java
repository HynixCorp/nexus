package us.jcedeno.nexus.arcade;

import java.util.List;
import java.util.Random;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.arcade.ArcadeArena.Cell;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArenaRulesTest {
    @Test void colorBagsCoverTheWholeBoardAndUseEveryColor() {
        var colors = List.of(Material.RED_CONCRETE, Material.OCHRE_FROGLIGHT);
        var pattern = BlockParty.pattern(8, 2, colors, new Random(17));
        assertThat(pattern).hasSize(17 * 17);
        assertThat(pattern.values()).containsAll(colors);
        assertThat(pattern.get(new Cell(-8, 0, -8))).isEqualTo(pattern.get(new Cell(-7, 0, -7)));
        assertThat(RoundRules.accelerate(120, 35, 10, 1)).isEqualTo(110);
        assertThat(RoundRules.accelerate(120, 35, 10, 12)).isEqualTo(35);
    }

    @Test void wallChecksExtentOfFeetAndHeadAgainstTheCutout() {
        var shape = new WallShape(WallShape.parse("..#/.##/###", 7), -1);
        assertThat(shape.fits(new BoundingBox(-0.8, 81, 0, -0.2, 82.8, 0.6), 80, 3)).isTrue();
        assertThat(shape.fits(new BoundingBox(-0.3, 81, 0, 0.3, 82.8, 0.6), 80, 3)).isFalse();
        assertThat(shape.fits(new BoundingBox(-0.8, 81.7, 0, -0.2, 83.5, 0.6), 80, 3)).isFalse();
        assertThatIllegalArgumentException().isThrownBy(() -> WallShape.parse(".#/##/##", 7));
    }

    @Test void displayRayPicksTheNearestInReachAndRespectsCover() {
        var origin = new Vector(0, 0.45, 0);
        var direction = new Vector(0, 0, 1);
        var nearest = new ArenaAim.Target<>("nearest", new BoundingBox(-0.5, 0, 2, 0.5, 1, 3));
        var far = new ArenaAim.Target<>("far", new BoundingBox(-0.5, 0, 4, 0.5, 1, 5));
        assertThat(ArenaAim.nearest(origin, direction, 6, null, List.of(far, nearest))).contains("nearest");
        assertThat(ArenaAim.nearest(origin, direction, 1.5, null, List.of(nearest))).isEmpty();
        assertThat(ArenaAim.nearest(origin, direction, 6, new RayTraceResult(new Vector(0, 0.45, 1.8)),
            List.of(nearest, far))).isEmpty();
    }

    @Test void railgunUsesTheCombinedRayAndPassesThePlayerFilterToPaper() {
        var world = mock(World.class);
        var eye = new Location(world, 0, 82, 0);
        var victim = mock(Player.class);
        var obstruction = mock(Entity.class);
        var hit = new RayTraceResult(new Vector(0, 82, 3), victim);
        when(world.rayTrace(eq(eye), eq(new Vector(0, 0, 1)), eq(40.0), eq(FluidCollisionMode.NEVER),
            eq(true), eq(0.0), any())).thenAnswer(invocation -> {
                java.util.function.Predicate<Entity> targets = invocation.getArgument(6);
                assertThat(targets.test(victim)).isTrue();
                assertThat(targets.test(obstruction)).isFalse();
                return hit;
            });
        assertThat(ArenaAim.trace(eye, 40, victim::equals)).isSameAs(hit);
    }

    @Test void paintballEndsOnTheKillLimitTimeoutOrAnEmptySide() {
        assertThat(RoundRules.leadingSide(14, 8, 15, false, true, true)).isEqualTo(-2);
        assertThat(RoundRules.leadingSide(15, 8, 15, false, true, true)).isZero();
        assertThat(RoundRules.leadingSide(6, 8, 15, true, true, true)).isEqualTo(1);
        assertThat(RoundRules.leadingSide(6, 6, 15, true, true, true)).isEqualTo(-1);
        assertThat(RoundRules.leadingSide(14, 8, 15, false, false, true)).isEqualTo(1);
    }
}
