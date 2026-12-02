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

    private int hits;
    private long nextHit;

    /** Returns remaining hits, or -1 when this egg cannot take damage. */
    int hit(BedWarsSettings.EggRules rules, long tick) {
        if (!bed || tick < nextHit) return -1;
        nextHit = tick + rules.cooldownTicks();
        return rules.hits() - ++hits;
    }

    boolean hasBed() { return bed; }
    boolean removeBed() {
        if (!bed) return false;
        bed = false;
        return true;
    }

    boolean contains(Player player) { return roster.members().contains(player.getUniqueId()); }
}
