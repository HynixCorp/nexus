package us.jcedeno.nexus.game.participant;

import java.util.Optional;
import java.util.UUID;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.team.Team;

/** A player taking part in the match (persists across disconnects until eliminated). */
public interface Participant {
    UUID uuid();
    String name();
    Optional<Player> player();
    State state();
    Optional<Team> team();
    int kills();

    /** Current integral match delta, zero for an untracked stat. Built-in keys include kills, deaths, assists and damage_dealt. */
    default long stat(String key) { return "kills".equals(key) ? kills() : 0; }

    enum State { ALIVE, DISCONNECTED, ELIMINATED, SPECTATING }
}
