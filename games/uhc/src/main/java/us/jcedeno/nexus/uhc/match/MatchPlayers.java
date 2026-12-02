package us.jcedeno.nexus.uhc.match;

import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.core.NexusApi;
import java.time.Duration;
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

    @EventHandler(priority = EventPriority.HIGH)
    public void quit(PlayerQuitEvent event) {
        chat.quit(event.getPlayer());
        hud.hide(event.getPlayer());
        match.quit(event.getPlayer());
    }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() != match.session()) return;
        String player = event.participant().name();
        if (event.cause() == us.jcedeno.nexus.game.GameSession.EliminationCause.DISQUALIFIED) {
            match.text().broadcast("combat.dq", "player", player);
        } else if (event.killer().isPresent()) {
            match.text().broadcast("combat.killed", "player", player, "killer", event.killer().orElseThrow().name());
        } else {
            match.text().broadcast("combat.died", "player", player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void eliminationCosmetic(ParticipantEliminatedEvent event) {
        if (event.session() != match.session() || event.cause() == EliminationCause.DISQUALIFIED
                || event.cause() == EliminationCause.DISCONNECTED) return;
        event.participant().player().ifPresent(victim -> {
            var position = victim.getLocation();
            var cosmetics = NexusApi.get().cosmetics();
            cosmetics.death(victim, position);
            event.killer().flatMap(Participant::player)
                .ifPresent(killer -> cosmetics.kill(killer, victim, position, true));
        });
    }

    @EventHandler
    public void victoryCosmetic(GameEndEvent event) {
        if (event.session() != match.session() || !match.started()) return;
        var online = event.winners().stream().flatMap(winner -> winner.player().stream()).toList();
        if (!online.isEmpty()) {
            var duration = Duration.ofSeconds(match.rules().number(us.jcedeno.nexus.uhc.config.Rule.END_DELAY));
            NexusApi.get().cosmetics().victory(online, duration);
        }
    }
}
