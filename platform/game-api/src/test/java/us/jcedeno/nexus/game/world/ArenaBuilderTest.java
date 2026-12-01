package us.jcedeno.nexus.game.world;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.plugin.*;
import org.bukkit.scheduler.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArenaBuilderTest {
    @Test void platformWaitsForChunksAndRespectsTheTickBudget() {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var scheduler = mock(BukkitScheduler.class);
            var plugin = mock(Plugin.class);
            var events = mock(PluginManager.class);
            var world = mock(World.class);
            var block = mock(Block.class);
            var timer = mock(BukkitTask.class);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getPluginManager).thenReturn(events);
            var work = new AtomicReference<Runnable>();
            when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), eq(1L), eq(1L))).thenAnswer(call -> {
                work.set(call.getArgument(1));
                return timer;
            });
            var loading = new CompletableFuture<Chunk>();
            when(world.getChunkAtAsync(anyInt(), anyInt())).thenReturn(loading);
            when(world.isChunkLoaded(anyInt(), anyInt())).thenAnswer(ignored -> loading.isDone());
            when(world.getMaxHeight()).thenReturn(320);
            when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(block);

            var ready = new ArenaBuilder(plugin, 3).circularPlatform(new Location(world, 8, 64, 8), 2, 2);
            work.get().run();
            work.get().run();
            verify(world, times(1)).getChunkAtAsync(0, 0);
            verifyNoInteractions(block);
            loading.complete(mock(Chunk.class));
            work.get().run();
            verify(block, times(3)).setType(Material.SMOOTH_STONE, false);
            assertThat(ready).isNotDone();
            for (int i = 0; i < 4; i++) work.get().run();
            verify(block, times(13)).setType(Material.SMOOTH_STONE, false);
            assertThat(ready.join().spawns()).hasSize(2);
            var center = ready.join().center();
            center.add(0, 99, 0);
            assertThat(ready.join().center().getY()).isEqualTo(65);
        }
    }
}
