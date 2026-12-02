package us.jcedeno.nexus.arcade;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.bukkit.entity.Player;

/** Shared spawn protection for combat modes with immediate respawns. */
abstract class RespawningGame extends Microgame {
    private final Map<UUID, Long> protection = new HashMap<>();
    private final int immunity;

    RespawningGame(ArcadeMatch match, ArcadeSettings.Mode mode, Random random) {
        super(match, mode, random);
        immunity = match.settings.integer("arcade." + mode.id() + ".respawn-immunity-ticks", 0, 100);
    }

    abstract void spawn(Player player);

    final void protect(Player player) {
        protection.put(player.getUniqueId(), tick + immunity);
    }

    final boolean protectedFromHit(Player player) {
        return protection.getOrDefault(player.getUniqueId(), 0L) > tick;
    }

    @Override void fell(Player player) {
        death(player, null, false);
        spawn(player);
    }
}
