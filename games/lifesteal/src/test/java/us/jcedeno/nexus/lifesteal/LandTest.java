package us.jcedeno.nexus.lifesteal;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LandTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void claimToolTrustAndOverlapAreEnforcedThroughBlockEvents() {
        var owner = paper.server().addPlayer("Owner");
        var visitor = paper.server().addPlayer("Visitor");
        var game = mock(LifestealPlugin.class);
        var config = new YamlConfiguration();
        config.set("claims.tool","GOLDEN_HOE");
        when(game.getConfig()).thenReturn(config);
        when(game.number("claims.max-edge", 1, 512)).thenReturn(10);
        when(game.number("claims.max-per-player", 1, 100)).thenReturn(2);
        when(game.number("teams.max-trusted", 0, 100)).thenReturn(1);
        when(game.ready()).thenReturn(true);
        when(game.playing(any())).thenReturn(true);
        game.combat = mock(Combat.class);
        game.season = new Season();
        var land = new Land(game);
        var inside = owner.getLocation().getBlock();
        select(land, owner, inside, Action.LEFT_CLICK_BLOCK);
        select(land, owner, inside.getRelative(2,2,2), Action.RIGHT_CLICK_BLOCK);
        assertThat(land.create(owner)).isTrue();
        select(land, visitor, inside, Action.LEFT_CLICK_BLOCK);
        select(land, visitor, inside.getRelative(-2,-2,-2), Action.RIGHT_CLICK_BLOCK);
        assertThat(land.create(visitor)).isFalse();
        var broken = new BlockBreakEvent(inside, visitor);
        land.destroy(broken);
        assertThat(broken.isCancelled()).isTrue();
        assertThat(land.edit(owner,"trust",visitor.getUniqueId())).isTrue();
        broken = new BlockBreakEvent(inside, visitor);
        land.destroy(broken);
        assertThat(broken.isCancelled()).isFalse();
        assertThat(land.edit(owner,"untrust",visitor.getUniqueId())).isTrue();
        assertThat(land.edit(owner,"unclaim",null)).isTrue();
        assertThat(land.at(inside.getLocation())).isNull();
    }

    private static void select(Land land, Player p, Block block, Action action) {
        var event = new PlayerInteractEvent(p,action,new ItemStack(Material.GOLDEN_HOE),block,BlockFace.UP,EquipmentSlot.HAND);
        land.interact(event);
        assertThat(event.useInteractedBlock()).isEqualTo(org.bukkit.event.Event.Result.DENY);
    }
}
