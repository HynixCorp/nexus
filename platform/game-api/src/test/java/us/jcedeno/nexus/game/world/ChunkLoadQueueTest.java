package us.jcedeno.nexus.game.world;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ChunkLoadQueueTest {
    @Test void capsOutstandingRequestsAndReturnsCompletedChunksInPlanOrder() {
        var world = mock(World.class);
        var first = new CompletableFuture<Chunk>();
        var second = new CompletableFuture<Chunk>();
        var third = new CompletableFuture<Chunk>();
        var chunk = mock(Chunk.class);
        when(world.getChunkAtAsync(-1, 0, true)).thenReturn(first);
        when(world.getChunkAtAsync(0, 0, true)).thenReturn(second);
        when(world.getChunkAtAsync(1, 0, true)).thenReturn(third);
        var loads = new ChunkLoadQueue<>(world, List.of(-1, 0, 1), x -> new ChunkLoadQueue.Position(x, 0), 2);

        loads.request();
        second.complete(chunk);
        assertThat(loads.pollReady()).isNull();
        loads.request();
        verify(world, never()).getChunkAtAsync(1, 0, true);

        first.complete(chunk);
        assertThat(loads.pollReady()).isEqualTo(new ChunkLoadQueue.Loaded<>(-1, chunk));
        loads.request();
        verify(world).getChunkAtAsync(1, 0, true);
        assertThat(loads.pollReady()).isEqualTo(new ChunkLoadQueue.Loaded<>(0, chunk));
        assertThat(loads.exhausted()).isFalse();
        third.complete(chunk);
        assertThat(loads.pollReady()).isEqualTo(new ChunkLoadQueue.Loaded<>(1, chunk));
        assertThat(loads.exhausted()).isTrue();
    }

    @Test void reportsTheOriginalChunkLoadFailure() {
        var world = mock(World.class);
        var failure = new IllegalStateException("Could not load chunk");
        when(world.getChunkAtAsync(0, 0, true)).thenReturn(CompletableFuture.failedFuture(failure));
        var loads = new ChunkLoadQueue<>(world, List.of(0), x -> new ChunkLoadQueue.Position(x, 0), 1);
        loads.request();
        assertThatThrownBy(loads::pollReady).isInstanceOf(CompletionException.class).hasCause(failure);
    }
}
