package us.jcedeno.nexus.bedwars;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static us.jcedeno.nexus.bedwars.BedWarsMatch.number;

import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.chat.SignedMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;

/** Entry point for an official or player-hosted Bed Wars match. */
public final class BedWarsPlugin extends JavaPlugin {
    private BedWarsMatch match;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var source = new GameSettings(api.context().settings(), getConfig());
        var settings = BedWarsSettings.load(source, api.context().maxPlayers(), LocalDate.now(ZoneOffset.UTC));
        getConfig().set("game.mode", settings.mode().id);
        var catalog = new ShopCatalog(shopConfig());
        api.messages().registerBundle(this);
        var definition = new GameDefinition("bedwars", "Bed Wars", settings.minimum(), settings.capacity(),
            java.util.Arrays.stream(BedWarsSettings.Mode.values()).map(mode -> mode.id).toList());
        var configuredMode = source.overrides().getOrDefault("game.mode", settings.mode().id);
        GameBootstrap.start(this, definition, Map.of(configuredMode, "teams-" + settings.mode().size), session -> {
            match = new BedWarsMatch(this, api, session, settings, catalog);
            getServer().getPluginManager().registerEvents(new BedWarsEvents(match), this);
            return match.waiting();
        });
        getServer().getOnlinePlayers().forEach(player -> match.joined(player, false));
        commands();
    }

    private YamlConfiguration shopConfig() {
        var file = getDataFolder().toPath().resolve("shop.yml").toFile();
        if (!file.isFile()) saveResource("shop.yml", false);
        var yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (IOException | InvalidConfigurationException failure) {
            throw new IllegalStateException("Could not load Bed Wars shop.yml", failure);
        }
        return yaml;
    }

    private void commands() {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var game = Commands.literal("bedwars").requires(source -> source.getSender() instanceof Player);
            game.then(Commands.literal("shop").executes(context -> match.shopCommand((Player) context.getSource().getSender(), false)));
            game.then(Commands.literal("upgrades").executes(context -> match.shopCommand((Player) context.getSource().getSender(), true)));
            game.then(Commands.literal("host").requires(source -> source.getSender() instanceof Player player && match.host(player))
                .then(Commands.literal("start").executes(context -> match.hostStart((Player) context.getSource().getSender())))
                .then(Commands.literal("cancel").executes(context -> match.hostCancel((Player) context.getSource().getSender()))));
            event.registrar().register(game.build());
            event.registrar().register(Commands.literal("shout").requires(source -> source.getSender() instanceof Player)
                .then(Commands.argument("message", StringArgumentType.greedyString()).executes(context ->
                    shout((Player) context.getSource().getSender(), StringArgumentType.getString(context, "message")))).build());
        });
    }

    private int shout(Player sender, String raw) {
        String message = raw.strip();
        if (match.settings.mode().size == 1 || !match.fighter(sender) || message.isEmpty()
            || message.charAt(0) == '@' || message.length() > 256) {
            match.tell(sender, "shout.unavailable");
            return 0;
        }
        var life = match.life(sender);
        if (match.time() < life.shoutAt) {
            match.tell(sender, "shout.cooldown", number("seconds", Math.ceilDiv(life.shoutAt - match.time(), 20)));
            return 0;
        }
        var viewers = new LinkedHashSet<Audience>(getServer().getOnlinePlayers());
        viewers.add(getServer().getConsoleSender());
        var body = Component.text(message);
        ChatRenderer renderer = (source, name, text, viewer) -> match.text(viewer, "shout.message", component("name", name), component("body", text));
        // Use Paper's chat event so the normal mute checks, role display and report context still apply.
        var chat = new AsyncChatEvent(false, sender, viewers, renderer, body, body, SignedMessage.system(message, null));
        if (!chat.callEvent()) return 0;
        life.shoutAt = match.time() + 20L * match.settings.shoutCooldown();
        for (Audience viewer : chat.viewers()) {
            viewer.sendMessage(chat.renderer().render(sender, sender.displayName(), chat.message(), viewer));
        }
        return 1;
    }

    @Override
    public void onDisable() {
        if (match != null) match.close();
    }
}
