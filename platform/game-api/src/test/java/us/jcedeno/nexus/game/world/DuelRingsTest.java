package us.jcedeno.nexus.game.world;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DuelRingsTest {
    @Test void waitsForChunkAndHonoursPerTickBudgetBeforeOpeningTheArena() {
        var plugin = mock(Plugin.class);
        var server = mock(Server.class);
        var world = mock(World.class);
        var chunk = mock(Chunk.class);
        var block = mock(Block.class);
        var pending = new CompletableFuture<Chunk>();
        when(plugin.getServer()).thenReturn(server);
        when(server.getWorlds()).thenReturn(List.of(world));
        when(world.getMaxHeight()).thenReturn(320);
        when(world.getChunkAtAsync(0, 0, true)).thenReturn(pending);
        when(chunk.addPluginChunkTicket(plugin)).thenReturn(true);
        when(chunk.getBlock(anyInt(), anyInt(), anyInt())).thenReturn(block);
        when(block.getType()).thenReturn(Material.AIR);
        var rings = new DuelRings(plugin, 2, 64);

        rings.tick();
        rings.tick();
        verifyNoInteractions(chunk);
        assertThat(rings.ready()).isFalse();
        pending.complete(chunk);
        rings.tick();
        verify(chunk).addPluginChunkTicket(plugin);
        verify(chunk, times(64)).getBlock(anyInt(), anyInt(), anyInt());
        assertThat(rings.ready()).isFalse();

        for (int i = 1; i < 40; i++) rings.tick();
        assertThat(rings.ready()).isTrue();
        verify(block).setType(Material.ANVIL, false);
        assertThat(rings.inStand(rings.stand(0))).isTrue();
        assertThat(rings.inPit(rings.corner(0, true), 0)).isTrue();
        assertThat(rings.inPit(rings.stand(0), 0)).isFalse();
        rings.close();
        verify(world).removePluginChunkTicket(0, 0, plugin);
    }
}
