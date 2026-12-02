package us.jcedeno.nexus.bedwars;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.team.Team;

/** The base and mutable objectives of one assigned team. */
final class BedWarsTeam {
    final ArenaPlan.Base base;
    final Team roster;
    final TeamProgress progress = new TeamProgress();
    final Set<UUID> intruders = new HashSet<>();
    private boolean bed = true;

    BedWarsTeam(ArenaPlan.Base base, Team roster) { this.base = base; this.roster = roster; }

    boolean hasBed() { return bed; }
    boolean removeBed() {
        if (!bed) return false;
        bed = false;
        return true;
    }

    boolean contains(Player player) { return roster.members().contains(player.getUniqueId()); }
}
