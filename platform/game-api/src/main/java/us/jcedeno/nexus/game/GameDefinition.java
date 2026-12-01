package us.jcedeno.nexus.game;

import java.util.List;

/**
 * Static description of a minigame.
 *
 * @param id          game type id used across the platform ("uhc", "meetup", "hungergames", "skywars", "fightclub")
 * @param displayName MiniMessage display name
 * @param minPlayers  players required to start the countdown
 * @param maxPlayers  hard cap of participants
 * @param modes       queue modes, e.g. "solo", "duos", "teams-4"; first is the default
 */
public record GameDefinition(String id, String displayName, int minPlayers, int maxPlayers, List<String> modes) {
    public GameDefinition {
        modes = List.copyOf(modes);
        if (minPlayers < 1 || maxPlayers < minPlayers) {
            throw new IllegalArgumentException("invalid player bounds");
        }
    }
}
