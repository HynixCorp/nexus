package us.jcedeno.nexus.core.text;

import com.google.protobuf.ByteString;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.Locale;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.identity.PaperPreferences;

/** Clickable language selector backed by slot zero of the player's ui.locale namespace. */
public final class LanguageCommand implements Listener {
    private final YamlMessages messages;
    private final PaperPreferences.Watch watch;

    /** Installs the command and subscribes to the player's network preference when available. */
    public LanguageCommand(JavaPlugin plugin, YamlMessages messages, PaperPreferences preferences) {
        this.messages = messages;
        watch = preferences == null ? null : preferences.watch(plugin, "ui.locale", (player, result) ->
            messages.override(player, result.getDocumentsList().stream().filter(d -> d.getSlot() == 0)
                .map(d -> d.getData().toStringUtf8()).findFirst().orElse("")), (player, error) -> {});
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var root = Commands.literal("language").requires(source -> source.getSender() instanceof Player)
                .executes(ctx -> show((Player) ctx.getSource().getSender()));
            for (String id : MessageLocales.BUNDLES) root.then(Commands.literal(id)
                .executes(ctx -> select((Player) ctx.getSource().getSender(), id)));
            root.then(Commands.literal("auto").executes(ctx -> select((Player) ctx.getSource().getSender(), "auto")));
            event.registrar().register(root.build());
        });
    }

    private int show(Player player) {
        messages.send(player, "language.title");
        for (String id : MessageLocales.BUNDLES) {
            Locale locale = MessageLocales.supported(id);
            player.sendMessage(Component.text(locale.getDisplayName(locale)).clickEvent(ClickEvent.runCommand("/language " + id)));
        }
        player.sendMessage(messages.translate(player, "language.auto").clickEvent(ClickEvent.runCommand("/language auto")));
        return 1;
    }

    private int select(Player player, String id) {
        if (watch == null) {
            messages.override(player, id);
            messages.send(player, "language.session");
            return 1;
        }
        watch.save(player, 0, ByteString.copyFromUtf8(id)).whenComplete((saved, failure) -> {
            if (!player.isOnline()) return;
            if (failure == null) messages.override(player, saved.getData().toStringUtf8());
            messages.send(player, failure == null ? "language.saved" : "language.failed");
        });
        return 1;
    }

    /** Releases the session override when its connection closes. */
    @EventHandler
    public void quit(PlayerQuitEvent event) { messages.override(event.getPlayer(), ""); }
}
