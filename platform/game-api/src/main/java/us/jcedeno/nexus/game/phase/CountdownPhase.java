package us.jcedeno.nexus.game.phase;

import java.util.function.Supplier;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.title.Title;
import org.bukkit.Sound;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.proto.v1.GameState;

/** Protected, abortable lobby countdown. Duration comes from game.countdown-seconds. */
public class CountdownPhase extends WaitingPhase {
    private final Supplier<Phase> waiting;
    private final Supplier<Phase> playing;
    private final int seconds;
    private final GameMessages messages;
    public CountdownPhase(GameSession session, Supplier<Phase> waiting, Supplier<Phase> playing) {
        super(session, playing);
        this.waiting = waiting;
        this.playing = playing;
        seconds = GameSettings.of(session).integer("game.countdown-seconds", 10, 0, 3600);
        messages = new GameMessages(session.plugin());
    }
    public String id() { return "countdown"; }
    public GameState gameState() { return GameState.GAME_STATE_STARTING; }
    public void onTick(long ticks) {
        if (ready() < minimum) {
            session.transition(waiting.get());
            return;
        }
        if (ticks >= seconds * 20L) {
            session.transition(playing.get());
        } else if ((ticks - 1) % 20 == 0) {
            var left = Placeholder.unparsed("seconds", Long.toString(seconds - (ticks - 1) / 20));
            for (var player : session.plugin().getServer().getOnlinePlayers()) {
                player.showTitle(Title.title(messages.text(player, "game.countdown", left), net.kyori.adventure.text.Component.empty()));
                player.playSound(player, Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1f);
            }
        }
    }
}
