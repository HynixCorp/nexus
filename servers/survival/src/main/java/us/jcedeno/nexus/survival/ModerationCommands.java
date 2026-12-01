package us.jcedeno.nexus.survival;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import io.papermc.paper.ban.BanListType;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.command.CommandSupport;

/**
 * Local {@code /ban}, {@code /kick} and {@code /pardon} for world managers. They take the place of
 * the vanilla commands, which world managers are no longer granted, and enforce world roles through
 * {@link WorldModeration}: an admin cannot remove the owner or another admin.
 */
final class ModerationCommands {
    private static final String PLAYER = "player", REASON = "reason";
    private final SurvivalPlugin plugin;
    private final WorldModeration moderation;

    ModerationCommands(SurvivalPlugin plugin, WorldModeration moderation) {
        this.plugin = plugin;
        this.moderation = moderation;
    }

    void register(Commands registrar) {
        registrar.register(withReason(literal("ban"), Commands.argument(PLAYER, StringArgumentType.word())
            .suggests(names(false)), this::ban).build(), describe("ban"));
        registrar.register(withReason(literal("kick"), CommandSupport.onlinePlayer(PLAYER), this::kick).build(), describe("kick"));
        registrar.register(literal("pardon").then(Commands.argument(PLAYER, StringArgumentType.word())
            .suggests(names(true)).executes(this::pardon)).build(), describe("pardon"), List.of("unban"));
    }

    /** Delegated alternatives to the owner's target-taking vanilla commands. */
    void addManagerTools(LiteralArgumentBuilder<CommandSourceStack> server) {
        server.then(literal("tp").then(CommandSupport.onlinePlayer(PLAYER).executes(ctx ->
            moderation.teleportTo((Player) ctx.getSource().getSender(), CommandSupport.resolveOnlinePlayer(ctx, PLAYER)) ? 1 : 0)));
        server.then(literal("gamemode").then(Commands.argument("mode", ArgumentTypes.gameMode()).executes(ctx ->
            moderation.setOwnMode((Player) ctx.getSource().getSender(), ctx.getArgument("mode", GameMode.class)) ? 1 : 0)));
        var whitelist = literal("whitelist");
        for (boolean add : List.of(true, false)) {
            whitelist.then(Commands.literal(add ? "add" : "remove").then(Commands.argument(PLAYER, StringArgumentType.word())
                .suggests(names(false)).executes(ctx -> {
                    var sender = ctx.getSource().getSender();
                    moderation.lookup(sender, StringArgumentType.getString(ctx, PLAYER),
                        profile -> moderation.whitelist(sender, profile, add));
                    return 1;
                })));
        }
        server.then(whitelist);
    }

    private LiteralArgumentBuilder<CommandSourceStack> literal(String name) {
        return Commands.literal(name).requires(source -> moderation.manager(source.getSender()));
    }

    private String describe(String command) {
        return PlainTextComponentSerializer.plainText().serialize(
            plugin.msg(plugin.getServer().getConsoleSender(), "commands." + command));
    }

    private interface Action {
        int run(CommandContext<CommandSourceStack> context, String reason) throws CommandSyntaxException;
    }

    /** Adds {@code <player> [reason]} to a command. */
    private static <T> LiteralArgumentBuilder<CommandSourceStack> withReason(
        LiteralArgumentBuilder<CommandSourceStack> command,
        RequiredArgumentBuilder<CommandSourceStack, T> player, Action action
    ) {
        return command.then(player.executes(context -> action.run(context, ""))
            .then(Commands.argument(REASON, StringArgumentType.greedyString())
                .executes(context -> action.run(context, StringArgumentType.getString(context, REASON)))));
    }

    /** Suggests online players, or locally banned profiles, that the sender is allowed to act against. */
    private SuggestionProvider<CommandSourceStack> names(boolean banned) {
        return (context, builder) -> {
            var sender = context.getSource().getSender();
            String typed = builder.getRemainingLowerCase();
            Stream<String> names = banned
                ? Bukkit.getBanList(BanListType.PROFILE).getEntries().stream()
                    .map(entry -> entry.getBanTarget() instanceof PlayerProfile profile
                        && profile.getId() != null && moderation.denial(sender, profile.getId()).isEmpty() ? profile.getName() : null)
                : Bukkit.getOnlinePlayers().stream()
                    .filter(player -> moderation.denial(sender, player.getUniqueId()).isEmpty()).map(Player::getName);
            names.filter(name -> name != null && name.toLowerCase(Locale.ROOT).startsWith(typed)).sorted().forEach(builder::suggest);
            return builder.buildFuture();
        };
    }

    private int ban(CommandContext<CommandSourceStack> context, String reason) {
        var sender = context.getSource().getSender();
        moderation.lookup(sender, StringArgumentType.getString(context, PLAYER), profile -> moderation.ban(sender, profile, reason));
        return 1;
    }

    private int kick(CommandContext<CommandSourceStack> context, String reason) throws CommandSyntaxException {
        return moderation.kick(context.getSource().getSender(), CommandSupport.resolveOnlinePlayer(context, PLAYER), reason) ? 1 : 0;
    }

    private int pardon(CommandContext<CommandSourceStack> context) {
        var sender = context.getSource().getSender();
        var profile = moderation.banned(StringArgumentType.getString(context, PLAYER));
        if (profile.isEmpty()) {
            sender.sendMessage(plugin.msg(sender, "not-banned"));
            return 0;
        }
        return moderation.pardon(sender, profile.get()) ? 1 : 0;
    }
}
