package us.jcedeno.nexus.testing;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import io.papermc.paper.entity.TeleportFlag;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.LightningStrike;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.plugin.Plugin;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.LightningStrikeMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.world.ChunkMock;
import org.mockbukkit.mockbukkit.world.WorldMock;

/** Supplies the small subset of unimplemented Paper operations needed by match simulations. */
@SuppressWarnings("unchecked") // Inherited MockBukkit Server#getBanList erasure.
final class PaperTestServer extends ServerMock {
    @Override public WorldMock addSimpleWorld(String name) {
        var world = new MatchWorld(this, new WorldCreator(name));
        addWorld(world);
        return world;
    }

    @Override public World createWorld(WorldCreator creator) {
        var world = new MatchWorld(this, creator);
        addWorld(world);
        return world;
    }

    @Override public PlayerMock addPlayer(String name) {
        var player = new PlayerMock(this, name) {
            @Override public CompletableFuture<Boolean> teleportAsync(Location location, TeleportCause cause,
                                                                       TeleportFlag... flags) {
                return CompletableFuture.completedFuture(teleport(location, cause, flags));
            }
        };
        addPlayer(player);
        return player;
    }

    private record Position(int x, int z) {}

    private static final class MatchWorld extends WorldMock {
        private final ServerMock server;
        private final Map<Position, Set<Plugin>> tickets = new HashMap<>();
        private long fullTime;

        MatchWorld(ServerMock server, WorldCreator creator) {
            super(creator);
            this.server = server;
        }

        // MockBukkit links against a TimeSkipEvent constructor removed by this Paper API build.
        @Override public void setTime(long time) {
            fullTime += Math.floorMod(time - Math.floorMod(fullTime, 24_000L), 24_000L);
        }
        @Override public void setFullTime(long time) { fullTime = time; }
        @Override public long getFullTime() { return fullTime; }
        @Override public long getTime() { return Math.floorMod(fullTime, 24_000L); }

        @Override public CompletableFuture<Chunk> getChunkAtAsync(int x, int z, boolean generate, boolean urgent) {
            if (!generate && !isChunkLoaded(x, z)) return CompletableFuture.completedFuture(null);
            getChunkAt(x, z, generate);
            return CompletableFuture.completedFuture(new ChunkMock(this, x, z) {
                @Override public boolean addPluginChunkTicket(Plugin plugin) {
                    return MatchWorld.this.addPluginChunkTicket(x, z, plugin);
                }
            });
        }

        @Override public boolean addPluginChunkTicket(int x, int z, Plugin plugin) {
            return tickets.computeIfAbsent(new Position(x, z), ignored -> new HashSet<>()).add(plugin);
        }

        @Override public boolean removePluginChunkTicket(int x, int z, Plugin plugin) {
            var position = new Position(x, z);
            var owners = tickets.get(position);
            if (owners == null || !owners.remove(plugin)) return false;
            if (owners.isEmpty()) tickets.remove(position);
            return true;
        }

        @Override public LightningStrike strikeLightningEffect(Location location) {
            var lightning = new LightningStrikeMock(server, UUID.randomUUID());
            lightning.setLocation(location);
            lightning.setEffect(true);
            return lightning;
        }
    }
}
