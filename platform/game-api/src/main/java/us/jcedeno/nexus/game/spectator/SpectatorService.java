package us.jcedeno.nexus.game.spectator;

import org.bukkit.entity.Player;

/** Spectator mode: invisible, flying, teleport menu to alive players, hidden from participants. */
public interface SpectatorService {
    void makeSpectator(Player player);
    boolean isSpectator(Player player);
    void remove(Player player);
}
