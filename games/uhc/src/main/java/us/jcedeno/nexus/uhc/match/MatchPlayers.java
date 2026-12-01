package us.jcedeno.nexus.uhc.match;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.uhc.command.MatchChat;
import us.jcedeno.nexus.uhc.ui.MatchHud;

/** Routes platform connections to UHC and announces eliminations. */
public record MatchPlayers(UhcMatch match, MatchHud hud, MatchChat chat) implements Listener {
    @EventHandler
    public void join(PlayerJoinEvent event) {
        if (match.join(event.getPlayer())) hud.show(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) {
        chat.quit(event.getPlayer());
        hud.hide(event.getPlayer());
        match.quit(event.getPlayer());
    }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) {
        String player = event.participant().name();
        if (event.cause() == us.jcedeno.nexus.game.GameSession.EliminationCause.DISQUALIFIED) {
            match.text().broadcast("combat.dq", "player", player);
        } else if (event.killer().isPresent()) {
            match.text().broadcast("combat.killed", "player", player, "killer", event.killer().orElseThrow().name());
        } else {
            match.text().broadcast("combat.died", "player", player);
        }
    }
}
