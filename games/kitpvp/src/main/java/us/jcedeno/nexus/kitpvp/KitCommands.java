package us.jcedeno.nexus.kitpvp;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.GetProgressionLeaderboardRequest;
import us.jcedeno.nexus.proto.v1.ProgressionMetric;
import us.jcedeno.nexus.proto.v1.ProgressionPeriod;

final class KitCommands implements BasicCommand {
    private static final List<String> SUBCOMMANDS = List.of("kits", "preview", "kit", "style", "arena", "spawn", "layout", "top");
    private final KitMatch match;
    private final ProgressionClient progression;

    KitCommands(KitMatch match, ProgressionClient progression) {
        this.match = match;
        this.progression = progression;
    }

    @Override
    public boolean canUse(CommandSender sender) { return sender instanceof Player; }

    @Override
    public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (args.length == 0) return SUBCOMMANDS;
        List<String> choices = switch (args.length) {
            case 1 -> SUBCOMMANDS;
            case 2 -> switch (args[0]) {
                case "kit", "style", "preview", "layout" -> List.copyOf(match.rules.kits().keySet());
                case "arena" -> match.arena.rooms.stream().map(Arena.Room::id).toList();
                default -> List.of();
            };
            case 3 -> args[0].equals("layout") ? List.of("reset") : List.of();
            default -> List.of();
        };
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        return choices.stream().filter(value -> value.startsWith(prefix)).toList();
    }

    @Override
    public void execute(CommandSourceStack source, String[] args) {
        if (!(source.getSender() instanceof Player player)) return;
        var fighter = match.fighter(player);
        if (fighter == null) return;
        String command = args.length == 0 ? "kits" : args[0].toLowerCase(Locale.ROOT);
        String id = args.length < 2 ? "" : args[1].toLowerCase(Locale.ROOT);
        switch (command) {
            case "kits" -> kits(fighter);
            case "arena" -> {
                if (id.isEmpty()) arenas(fighter);
                else match.arena.rooms.stream().filter(room -> room.id().equals(id)).findFirst().ifPresentOrElse(
                    room -> match.returnToSpawn(fighter, room), () -> match.tell(player, "unknown-arena"));
            }
            case "spawn" -> match.returnToSpawn(fighter, fighter.room);
            case "top" -> leaderboard(fighter);
            case "kit", "preview", "style", "layout" -> {
                var kit = match.rules.kits().get(id);
                if (kit == null) {
                    match.tell(player, "unknown-kit");
                    return;
                }
                switch (command) {
                    case "kit" -> match.selectKit(fighter, kit);
                    case "preview" -> preview(fighter, kit);
                    case "style" -> match.style(fighter, kit);
                    case "layout" -> layout(fighter, kit, args.length < 3 ? "" : args[2]);
                    default -> throw new IllegalStateException("Unhandled kit command " + command);
                }
            }
            default -> match.tell(player, "usage");
        }
    }

    private void kits(Combat.Fighter fighter) {
        var player = fighter.player;
        match.api.menus().open(player, new Menu(match.text(player, "menu.kits"), 6) {
            @Override protected void render(MenuView view) {
                int slot = 0;
                for (var kit : match.rules.kits().values()) {
                    view.set(slot++, button(icon(kit), match.kitName(player, kit.id()),
                        List.of(level(fighter, kit), match.text(player, "menu.inspect"))), click -> preview(fighter, kit));
                }
                view.set(49, button(Material.COMPASS, match.text(player, "menu.open-arenas"), List.of()),
                    click -> arenas(fighter));
            }
        });
    }

    private void arenas(Combat.Fighter fighter) {
        var player = fighter.player;
        match.api.menus().open(player, new Menu(match.text(player, "menu.arenas"), 5) {
            @Override protected void render(MenuView view) {
                int slot = 0;
                for (var room : match.arena.rooms) {
                    var material = room.mixed() ? Material.COMPASS : icon(match.rules.kits().get(room.id()));
                    view.set(slot++, button(material, match.roomName(player, room), List.of()), click -> {
                        view.close();
                        match.returnToSpawn(fighter, room);
                    });
                }
                view.set(40, button(Material.ARROW, match.text(player, "menu.back"), List.of()),
                    click -> match.api.menus().back(player));
            }
        });
    }

    private void preview(Combat.Fighter fighter, KitRules.Loadout kit) {
        var player = fighter.player;
        match.api.menus().open(player, new Menu(match.text(player, "menu.preview",
            component("kit", match.kitName(player, kit.id()))), 6) {
            @Override protected void render(MenuView view) {
                kit.kit().items().forEach((slot, item) -> view.set(slot, match.roll(item)));
                int slot = 36;
                for (var entry : kit.kit().armor().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey()).toList()) {
                    if (slot >= 45) break;
                    view.set(slot++, match.roll(entry.getValue()));
                }
                view.set(45, button(Material.ARROW, match.text(player, "menu.back"), List.of()), click -> kits(fighter));
                view.set(49, button(Material.LIME_DYE, match.text(player, "menu.equip"), List.of(level(fighter, kit))), click -> {
                    match.selectKit(fighter, kit);
                    view.close();
                });
                var style = kit.hasAppearance(match.mastery(fighter, kit))
                    ? match.text(player, "menu.style-ready")
                    : match.text(player, "menu.style-locked", unparsed("kills", Integer.toString(kit.appearanceKills())));
                view.set(53, button(Material.GOLD_INGOT, match.text(player, "menu.style"), List.of(style)), click -> {
                    match.style(fighter, kit);
                    view.refresh();
                });
            }
        });
    }

    private Component level(Combat.Fighter fighter, KitRules.Loadout kit) {
        long kills = match.mastery(fighter, kit);
        return match.text(fighter.player, "menu.level", unparsed("level", Integer.toString(kit.level(kills))),
            unparsed("kills", Long.toString(kills)));
    }

    private static Material icon(KitRules.Loadout kit) {
        return kit.kit().items().entrySet().stream().min(java.util.Map.Entry.comparingByKey()).orElseThrow().getValue().material();
    }

    private static ItemStack button(Material material, Component name, List<Component> lore) {
        var item = ItemStack.of(material);
        item.editMeta(meta -> {
            meta.customName(name);
            meta.lore(lore);
        });
        return item;
    }

    private void layout(Combat.Fighter fighter, KitRules.Loadout kit, String order) {
        var player = fighter.player;
        if (order.isEmpty()) {
            match.tell(player, "layout-current", component("kit", match.kitName(player, kit.id())),
                unparsed("id", kit.id()), unparsed("order", match.layouts.current(player, kit.id())));
            return;
        }
        String value = order.equalsIgnoreCase("reset") ? KitLayouts.DEFAULT : order;
        if (!KitLayouts.valid(value)) {
            match.tell(player, "layout-invalid");
            return;
        }
        Schedulers.onMain(match.plugin, match.layouts.save(player, kit.id(), value), (result, failure) -> {
            if (match.fighter(player) == fighter) match.tell(player, failure == null ? "layout-saved" : "layout-unavailable");
        });
    }

    private void leaderboard(Combat.Fighter fighter) {
        var player = fighter.player;
        if (progression == null) {
            match.tell(player, "leaderboard.unavailable");
            return;
        }
        var request = GetProgressionLeaderboardRequest.newBuilder().setGameType("kitpvp").setStatKey("kills").setLimit(10)
            .setPeriod(ProgressionPeriod.PROGRESSION_PERIOD_ALL_TIME).setMetric(ProgressionMetric.PROGRESSION_METRIC_STAT)
            .build();
        Schedulers.onMain(match.plugin, progression.getLeaderboard(request), (result, failure) -> {
            if (match.fighter(player) != fighter) return;
            if (failure != null) {
                match.tell(player, "leaderboard.unavailable");
                return;
            }
            match.tell(player, "leaderboard.title");
            if (result.getEntriesCount() == 0) match.tell(player, "leaderboard.empty");
            result.getEntriesList().forEach(entry -> {
                var online = match.plugin.getServer().getPlayer(UUID.fromString(entry.getPlayer().getUuid()));
                var name = online == null ? Component.text(entry.getPlayer().getName()) : online.playerListName();
                if (name == null) name = online.displayName();
                match.tell(player, "leaderboard.line", component("player", name),
                    unparsed("rank", Long.toString(entry.getRank())), unparsed("score", Long.toString(entry.getValue())));
            });
        });
    }
}
