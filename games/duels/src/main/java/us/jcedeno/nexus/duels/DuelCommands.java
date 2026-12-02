package us.jcedeno.nexus.duels;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import java.util.*;
import java.util.function.BiConsumer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

final class DuelCommands implements BasicCommand {
    private final Duels game;
    private final DuelRatings ratings;

    DuelCommands(Duels game, DuelRatings ratings) {
        this.game = game;
        this.ratings = ratings;
    }

    @Override public boolean canUse(CommandSender sender) { return sender instanceof Player; }

    @Override public void execute(CommandSourceStack source, String[] args) {
        if (!(source.getSender() instanceof Player player)) return;
        if (args.length == 0) {
            game.text.tell(player, "usage");
            return;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "accept" -> target(player, args, game::accept);
            case "queue" -> game.queue(player);
            case "leave" -> game.leave(player);
            case "rematch" -> game.rematch(player);
            case "spectate" -> target(player, args, game::spectate);
            case "inventory" -> {
                if (args.length == 2) game.inventory(player, args[1]);
                else game.text.tell(player, "usage");
            }
            case "kits" -> game.text.tell(player, "kits", "kits", String.join(", ", game.rules.kits().keySet()));
            case "rating" -> ratings.show(player, true);
            case "challenge" -> challenge(player, Arrays.copyOfRange(args, 1, args.length));
            default -> challenge(player, args);
        }
    }

    private void challenge(Player player, String[] args) {
        if (args.length < 1 || args.length > 3) {
            game.text.tell(player, "usage");
            return;
        }
        var target = game.plugin.getServer().getPlayerExact(args[0]);
        if (target == null) {
            game.text.tell(player, "player-unavailable");
            return;
        }
        var kit = game.rules.kits().get(args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : game.rules.defaultKit());
        if (kit == null) {
            game.text.tell(player, "kits", "kits", String.join(", ", game.rules.kits().keySet()));
            return;
        }
        int rounds = kit.bestOf();
        if (args.length == 3) {
            if (!args[2].matches("[13579]")) {
                game.text.tell(player, "rounds-invalid");
                return;
            }
            rounds = Integer.parseInt(args[2]);
        }
        game.challenge(player, target, kit, rounds);
    }

    private void target(Player player, String[] args, BiConsumer<Player, Player> action) {
        if (args.length != 2) {
            game.text.tell(player, "usage");
            return;
        }
        Player target = game.plugin.getServer().getPlayerExact(args[1]);
        if (target == null) game.text.tell(player, "player-unavailable");
        else action.accept(player, target);
    }

    @Override public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (args.length == 1) {
            var choices = new ArrayList<>(List.of("accept", "challenge", "queue", "leave", "kits", "rating", "rematch",
                "inventory", "spectate"));
            choices.addAll(names());
            return matching(choices, args[0]);
        }
        if (args.length == 2 && Set.of("accept", "challenge", "spectate", "inventory").contains(args[0]))
            return matching(names(), args[1]);
        if (args.length == 2 || args.length == 3 && args[0].equals("challenge"))
            return matching(game.rules.kits().keySet(), args[args.length - 1]);
        return List.of();
    }

    private List<String> names() { return game.plugin.getServer().getOnlinePlayers().stream().map(Player::getName).toList(); }

    private static List<String> matching(Collection<String> values, String prefix) {
        return values.stream().filter(value -> value.regionMatches(true, 0, prefix, 0, prefix.length())).toList();
    }

    BasicCommand spectate() {
        return new BasicCommand() {
            @Override public boolean canUse(CommandSender sender) { return sender instanceof Player; }

            @Override public void execute(CommandSourceStack source, String[] args) {
                if (source.getSender() instanceof Player player) {
                    if (args.length == 1 && args[0].equals("leave")) game.leave(player);
                    else target(player, args.length == 1 ? new String[]{"spectate", args[0]} : new String[0], game::spectate);
                }
            }

            @Override public Collection<String> suggest(CommandSourceStack source, String[] args) {
                return args.length == 1 ? matching(names(), args[0]) : List.of();
            }
        };
    }

    BasicCommand layout() {
        return new BasicCommand() {
            @Override public boolean canUse(CommandSender sender) { return sender instanceof Player; }

            @Override public void execute(CommandSourceStack source, String[] args) {
                if (!(source.getSender() instanceof Player player)) return;
                if (game.match(player) != null) {
                    game.text.tell(player, "busy");
                    return;
                }
                var kit = args.length == 1 ? game.rules.kits().get(args[0].toLowerCase(Locale.ROOT)) : null;
                if (kit == null) game.text.tell(player, "layout-usage", "kits", String.join(", ", game.rules.kits().keySet()));
                else if (game.layouts.writableSlots(player, kit.id()) == 0) game.text.tell(player, "layout-unavailable");
                else player.openInventory(new LayoutEditor(game, player, kit).getInventory());
            }

            @Override public Collection<String> suggest(CommandSourceStack source, String[] args) {
                return args.length == 1 ? matching(game.rules.kits().keySet(), args[0]) : List.of();
            }
        };
    }
}
