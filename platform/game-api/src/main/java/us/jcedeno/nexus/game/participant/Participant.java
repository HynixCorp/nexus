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

    enum State { ALIVE, DISCONNECTED, ELIMINATED, SPECTATING }
}
