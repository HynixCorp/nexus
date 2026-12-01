package us.jcedeno.nexus.core.command;

import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.ArgumentTypes;
import io.papermc.paper.command.brigadier.argument.resolvers.selector.PlayerSelectorArgumentResolver;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.scheduler.Schedulers;

/** Permission, player argument and asynchronous reply helpers for Paper Brigadier commands. */
public final class CommandSupport {
    private CommandSupport() {}

    /** A Brigadier requirement for the supplied Bukkit permission. */
    public static Predicate<CommandSourceStack> permission(String permission) {
        return source -> source.getSender().hasPermission(permission);
    }

    /** A Brigadier requirement that exposes the command only to players. */
    public static Predicate<CommandSourceStack> playerOnly() {
        return source -> source.getSender() instanceof Player;
    }

    /** Builds a native single online player selector argument. */
    public static RequiredArgumentBuilder<CommandSourceStack, PlayerSelectorArgumentResolver> onlinePlayer(String name) {
        return Commands.argument(name, ArgumentTypes.player());
    }

    /** Resolves the native online player selector against the current command source. */
    public static Player resolveOnlinePlayer(CommandContext<CommandSourceStack> context, String name) throws CommandSyntaxException {
        return context.getArgument(name, PlayerSelectorArgumentResolver.class).resolve(context.getSource()).getFirst();
    }

    /** Sends the component returned by the reply mapper on the Paper thread after a future completes. */
    public static <T> CompletableFuture<Void> reply(
        Plugin plugin, CommandSourceStack source, CompletionStage<T> result,
        BiFunction<? super T, ? super Throwable, Component> message
    ) {
        return Schedulers.onMain(plugin, result, (value, failure) -> source.getSender().sendMessage(message.apply(value, failure)));
    }
}
