package us.jcedeno.nexus.meetup;

import io.papermc.paper.math.Position;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import org.bukkit.Difficulty;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import us.jcedeno.nexus.game.participant.Participant;

/** Creates the arena and assigns separated, dry spawn points to each side. */
final class MeetupArena {
    private final MeetupTerrain terrain = new MeetupTerrain();
    private final World world;

    MeetupArena() {
        world = Objects.requireNonNull(WorldCreator.ofKey(new NamespacedKey("meetup", "arena_" + UUID.randomUUID()))
            .generator(terrain).generateStructures(false)
            .forcedSpawnPosition(Position.block(0, MeetupTerrain.GROUND + 1, 0), 0, 0).createWorld(),
            "Could not create Meetup arena");
        world.setAutoSave(false);
        world.setDifficulty(Difficulty.NORMAL);
        world.setTime(6000);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.NATURAL_HEALTH_REGENERATION, false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.PVP, true);
        world.setGameRule(GameRules.SPAWN_PHANTOMS, false);
        world.setGameRule(GameRules.LOCATOR_BAR, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.KEEP_INVENTORY, false);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        world.setGameRule(GameRules.SPECTATORS_GENERATE_CHUNKS, false);
    }

    World world() { return world; }
    Location center() { return new Location(world, 0.5, MeetupTerrain.GROUND + 1, 0.5); }

    void prepare(BorderSchedule schedule, Scenario scenario) {
        world.setGameRule(GameRules.FIRE_DAMAGE, scenario != Scenario.FIRELESS);
        var border = world.getWorldBorder();
        border.setCenter(0, 0);
        border.setDamageBuffer(0);
        border.setSize(schedule.startRadius() * 2.0);
    }

    void shrink(BorderSchedule schedule) {
        world.getWorldBorder().changeSize(schedule.finalRadius() * 2.0, schedule.shrinkSeconds() * 20L);
    }

    Map<UUID, Location> scatter(List<List<Participant>> groups, int radius, Random random) {
        var positions = ScatterLayout.place(groups.stream().map(List::size).toList(), radius, random,
            point -> MeetupTerrain.open(world.getSeed(), point.x(), point.z()));
        Map<UUID, Location> locations = new LinkedHashMap<>();
        for (int side = 0; side < groups.size(); side++) {
            for (int member = 0; member < groups.get(side).size(); member++) {
                var point = positions.get(side).get(member);
                Location spawn = new Location(world, point.x() + 0.5, MeetupTerrain.GROUND + 1, point.z() + 0.5);
                spawn.setDirection(center().toVector().subtract(spawn.toVector()));
                locations.put(groups.get(side).get(member).uuid(), spawn);
            }
        }
        return locations;
    }
}
