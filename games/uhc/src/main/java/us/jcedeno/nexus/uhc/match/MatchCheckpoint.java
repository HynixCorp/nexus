package us.jcedeno.nexus.uhc.match;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.World.Environment;
import us.jcedeno.nexus.uhc.combat.PlayerSnapshot;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.team.UhcTeams;
import us.jcedeno.nexus.uhc.world.MatchWorlds;

/** Detached match state. The writer never reads from live Paper objects. */
record MatchCheckpoint(int version, UhcStage stage, long matchTicks, boolean pvp,
                       Map<Rule, String> rules, Set<String> allowlist, MatchWorlds.Saved world,
                       UhcSession.Saved session, UhcTeams.Saved teams, Map<UUID, Inventory> inventories,
                       Map<UUID, PlayerSnapshot.Saved> deaths, Map<String, String> backpacks,
                       Map<String, Map<String, String>> scenarios, Staff staff) {
    static final int VERSION = 1;

    MatchCheckpoint {
        // Added after version 1 shipped. A checkpoint written without it has no guests or frozen players.
        if (staff == null || staff.guests() == null || staff.frozen() == null) staff = new Staff(Set.of(), Set.of());
        if (version != VERSION || stage == null || !stage.playing() || matchTicks < 0
                || world == null || session == null || teams == null || rules == null || allowlist == null
                || inventories == null || deaths == null || backpacks == null || scenarios == null) {
            throw new IllegalArgumentException("Invalid or unsupported UHC checkpoint");
        }
        if (!world.dimensions().containsKey(Environment.NORMAL)) {
            throw new IllegalArgumentException("UHC checkpoint has no overworld");
        }
    }

    record Inventory(PlayerSnapshot.Saved player, double health, boolean body) {}

    /** Moderation state a host set by hand, which a restart must not undo. */
    record Staff(Set<UUID> guests, Set<UUID> frozen) {}
}
