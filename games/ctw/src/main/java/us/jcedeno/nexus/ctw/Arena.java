package us.jcedeno.nexus.ctw;

import static us.jcedeno.nexus.ctw.StrandGenerator.*;

import java.util.ArrayList;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Door;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;

final class Arena {
    final World world;
    private final Rules rules;
    private final Plugin plugin;
    private final ChunkLoadQueue<ChunkLoadQueue.Position> chunks;
    private final java.util.List<ChunkLoadQueue.Position> tickets = new ArrayList<>();
    private boolean ready;

    Arena(Plugin plugin, World world, Rules rules) {
        this.world = world;
        this.plugin = plugin;
        this.rules = rules;
        var positions = new ArrayList<ChunkLoadQueue.Position>();
        for (int x = -LENGTH >> 4; x <= LENGTH >> 4; x++)
            for (int z = -WIDTH >> 4; z <= WIDTH >> 4; z++) positions.add(new ChunkLoadQueue.Position(x, z));
        chunks = new ChunkLoadQueue<>(world, positions, p -> p, 4);
        world.setAutoSave(false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setTime(6000);
    }

    boolean prepare() {
        if (ready) return true;
        chunks.request();
        for (var loaded = chunks.pollReady(); loaded != null; loaded = chunks.pollReady())
            if (loaded.chunk().addPluginChunkTicket(plugin)) tickets.add(loaded.job());
        if (!chunks.exhausted()) return false;
        for (Side side : Side.values()) for (int i = 0; i < rules.wools(); i++) {
            home(side, i).setType(side.wool(i), false);
            var entry = block(side, ROOM - 2, lane(i));
            var door = (Door) Material.WAXED_COPPER_DOOR.createBlockData();
            door.setFacing(side == Side.WEST ? BlockFace.EAST : BlockFace.WEST);
            entry.setBlockData(door, false);
            door.setHalf(Bisected.Half.TOP);
            entry.getRelative(BlockFace.UP).setBlockData(door, false);
            block(side, ROOM, lane(i)).getRelative(0, 3, 0).setType(Material.WAXED_COPPER_TRAPDOOR, false);
        }
        ready = true;
        return true;
    }

    private Block block(Side side, int x, int z) { return world.getBlockAt(side.sign * x, FLOOR + 1, z); }
    Block home(Side owner, int i) { return block(owner, ROOM, lane(i)); }
    Block target(Side team, int i) { return block(team, MONUMENT, socket(i)); }
    Location spawn(Side side) {
        return new Location(world, side.sign * SPAWN + .5, FLOOR + 1, .5, side.sign * 90, 0);
    }
    Location overlook() { return new Location(world, .5, FLOOR + 12, .5); }
    boolean sanctuary(Side side, Location p) {
        return world.equals(p.getWorld()) && Math.abs(p.getBlockX() - SPAWN * side.sign) <= rules.protection()
            && Math.abs(p.getBlockZ()) <= rules.protection() && Math.abs(p.getBlockY() - FLOOR - 1) <= rules.protection();
    }
    boolean buildable(Block b) {
        if (!world.equals(b.getWorld()) || Math.abs(b.getX()) > LENGTH || Math.abs(b.getZ()) > WIDTH
                || b.getY() <= FLOOR || b.getY() > FLOOR + rules.buildHeight()) return false;
        for (Side side : Side.values()) {
            if (sanctuary(side, b.getLocation())) return false;
            for (int i = 0; i < rules.wools(); i++) {
                if (Math.abs(b.getX() - ROOM * side.sign) <= 2 && Math.abs(b.getZ() - lane(i)) <= 2) return false;
                if (Math.abs(b.getX() - MONUMENT * side.sign) <= 1 && Math.abs(b.getZ() - socket(i)) <= 1) return false;
            }
        }
        return true;
    }

    void close() {
        for (var ticket : tickets) world.removePluginChunkTicket(ticket.x(), ticket.z(), plugin);
        tickets.clear();
    }
}
