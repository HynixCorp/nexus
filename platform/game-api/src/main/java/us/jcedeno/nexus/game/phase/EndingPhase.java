package us.jcedeno.nexus.game.phase;

import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Color;
import org.bukkit.FireworkEffect;
import org.bukkit.entity.Firework;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.proto.v1.GameState;

/** Announces winners, celebrates at their locations, and recycles after game.recycle-seconds. */
public class EndingPhase implements Phase {
    private final GameSession session;
    private final List<Participant> winners;
    public EndingPhase(GameSession session, Collection<Participant> winners) {
        this.session = session;
        this.winners = List.copyOf(winners);
    }
    public String id() { return "ending"; }
    public GameState gameState() { return GameState.GAME_STATE_ENDING; }
    public List<Listener> listeners() { return List.of(new LobbyProtection()); }
    public void onEnter() {
        var names = winners.stream().map(Participant::name).collect(Collectors.joining(", "));
        new GameMessages(session.plugin()).broadcast(names.isEmpty() ? "game.draw" : "game.winners", Placeholder.unparsed("names", names));
        for (var winner : winners) winner.player().ifPresent(player ->
            player.getWorld().spawn(player.getLocation(), Firework.class, firework -> {
                var meta = firework.getFireworkMeta();
                meta.setPower(1);
                meta.addEffect(FireworkEffect.builder().withColor(Color.YELLOW, Color.AQUA).withTrail().build());
                firework.setFireworkMeta(meta);
            }));
        session.recycle(Duration.ofSeconds(GameSettings.of(session).integer("game.recycle-seconds", 15, 0, 3600)));
    }
}
