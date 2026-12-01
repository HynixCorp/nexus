package us.jcedeno.nexus.uhc.command;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.uhc.match.UhcMatch;
import us.jcedeno.nexus.uhc.match.UhcStage;

/** Routes team and spectator messages on the server thread. */
public final class MatchChat implements Listener {
    private final UhcMatch match;
    private final Set<UUID> teamChat = new HashSet<>();

    /** Creates the chat router with public chat as the default for participants. */
    public MatchChat(UhcMatch match) { this.match = match; }

    /** Toggles team chat for normal chat messages. */
    public boolean toggle(Player player) {
        if (match.session().teams().teamSize() == 1 || match.session().teams().teamOf(player.getUniqueId()).isEmpty()) {
            throw new IllegalArgumentException("Join a team first");
        }
        UUID id = player.getUniqueId();
        if (teamChat.remove(id)) return false;
        teamChat.add(id);
        return true;
    }

    /** Sends a message to teammates still in contention. */
    public void team(Player player, Component content) {
        if (spectator(player) || match.session().teams().teamSize() == 1) {
            throw new IllegalArgumentException("Team chat is only available to active team members");
        }
        var team = match.session().teams().teamOf(player.getUniqueId())
                .orElseThrow(() -> new IllegalArgumentException("Join a team first"));
        for (UUID member : team.members()) {
            Player recipient = Bukkit.getPlayer(member);
            if (recipient != null && !spectator(recipient)) {
                match.text().send(recipient, "chat.team", "player", player.getName(), "message", content);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void chat(AsyncChatEvent event) {
        event.setCancelled(true);
        Player player = event.getPlayer();
        Component message = event.message();
        if (event.isAsynchronous()) {
            Bukkit.getScheduler().runTask(match.plugin(), () -> deliver(player, message));
        } else {
            deliver(player, message);
        }
    }

    private void deliver(Player player, Component message) {
        if (!player.isOnline()) return;
        if (spectator(player)) {
            Bukkit.getOnlinePlayers().stream().filter(recipient -> spectator(recipient) || match.moderator(recipient))
                    .forEach(recipient -> match.text().send(recipient, "chat.spectator", "player", player.getName(), "message", message));
        } else if (match.session().teams().teamSize() > 1 && teamChat.contains(player.getUniqueId())
                && match.session().teams().teamOf(player.getUniqueId()).isPresent()) {
            team(player, message);
        } else {
            match.text().broadcast("chat.public", "player", player.getName(), "message", message);
        }
    }

    private boolean spectator(Player player) {
        return (match.stage().locked() || match.moderator(player)) && match.session().spectators().isSpectator(player);
    }

    /** Releases the chat preference when a player leaves. */
    public void quit(Player player) { teamChat.remove(player.getUniqueId()); }
}
