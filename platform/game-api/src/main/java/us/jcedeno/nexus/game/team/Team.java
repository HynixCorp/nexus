package us.jcedeno.nexus.game.team;

import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.format.NamedTextColor;

public interface Team {
    String id();
    String name();
    NamedTextColor color();
    Set<UUID> members();
    boolean alive();
}
