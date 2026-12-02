package us.jcedeno.nexus.lobby;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput.OptionEntry;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.lobby.bedrock.BedrockScreens;
import org.bukkit.inventory.ItemFlag;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.proto.v1.ServerPhase;
import us.jcedeno.nexus.proto.v1.Visibility;

/** Shared presentation for chest screens, inventory tools and native Paper dialogs. */
final class LobbyUi {
    static final List<Integer> GRID = IntStream.range(9, 45).filter(slot -> slot % 9 != 0 && slot % 9 != 8)
        .boxed().toList();
    private final ItemStack frame = blankPane();
    private final LobbyPlugin plugin;
    private final NexusApi api;
    private final Map<UUID, Object> dialogs = new HashMap<>();
    private YamlConfiguration layout;
    private List<Game> games;

    LobbyUi(LobbyPlugin plugin, NexusApi api) {
        this.plugin = plugin;
        this.api = api;
        reload();
    }

    void reload() {
        File file = new File(plugin.getDataFolder(), "menus.yml");
        if (!file.isFile()) plugin.saveResource("menus.yml", false);
        layout = YamlConfiguration.loadConfiguration(file);
        try (var resource = plugin.getResource("menus.yml")) {
            if (resource != null) layout.setDefaults(YamlConfiguration.loadConfiguration(
                new java.io.InputStreamReader(resource, java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
        layout.options().copyDefaults(true);
        games = readGames(layout);
    }

    static List<Game> readGames(YamlConfiguration layout) {
        ConfigurationSection section = layout.getConfigurationSection("games");
        List<Game> entries = new ArrayList<>();
        if (section != null) {
            for (String id : section.getKeys(false)) {
                List<String> modes = section.getStringList(id + ".modes").stream().filter(mode -> !mode.isBlank())
                    .distinct().toList();
                if (!section.getBoolean(id + ".enabled", true)) continue;
                entries.add(new Game(id, section.getString(id + ".name", label(id)),
                    material(section.getString(id + ".icon"), Material.COMPASS), modes,
                    section.getString(id + ".leaderboard-stat", "wins"),
                    section.getBoolean(id + ".featured"), section.getBoolean(id + ".new"),
                    section.getString(id + ".mutator", ""), section.getStringList(id + ".ranked-modes")));
            }
        }
        return List.copyOf(entries);
    }

    List<Game> games() { return games; }

    record Game(String id, String name, Material icon, List<String> modes, String leaderboardStat,
                boolean featured, boolean fresh, String mutator, List<String> rankedModes) {}

    String gameName(String id) {
        return games.stream().filter(game -> game.id().equals(id)).map(Game::name).findFirst().orElseGet(() -> label(id));
    }

    Material gameIcon(String id, Material fallback) {
        return games.stream().filter(game -> game.id().equals(id)).map(Game::icon).findFirst().orElse(fallback);
    }

    static String label(String id) {
        return id.isBlank() ? "" : String.valueOf(Character.toUpperCase(id.charAt(0))) + id.substring(1).replace('-', ' ').replace('_', ' ');
    }

    Component text(Audience audience, String key, String... values) {
        TagResolver.Builder args = TagResolver.builder();
        for (int i = 0; i < values.length; i += 2) args.resolver(Placeholder.unparsed(values[i], values[i + 1]));
        return api.messages().translate(audience, "lobby." + key, args.build());
    }

    String plain(Audience audience, String key, String... values) {
        return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(text(audience, key, values));
    }

    void say(Player player, String key, String... values) {
        player.sendMessage(text(player, key, values));
    }

    void sound(Player player, String event) {
        String configured = layout.getString("sounds." + event, "");
        NamespacedKey key = NamespacedKey.fromString(configured);
        if (key != null) {
            player.playSound(Sound.sound(key, Sound.Source.PLAYER, 0.55f, 1.05f));
        }
    }

    String phase(Player player, ServerPhase phase) {
        return plain(player, "phase." + switch (phase) {
            case SERVER_PHASE_READY -> "ready";
            case SERVER_PHASE_HIBERNATED -> "sleeping";
            case SERVER_PHASE_RESTORING -> "restoring";
            case SERVER_PHASE_STARTING, SERVER_PHASE_PENDING -> "starting";
            case SERVER_PHASE_DRAINING, SERVER_PHASE_HIBERNATING, SERVER_PHASE_STOPPING -> "stopping";
            case SERVER_PHASE_FAILED -> "failed";
            case SERVER_PHASE_TERMINATED -> "ended";
            default -> "pending";
        });
    }

    String visibility(Player player, Visibility visibility) {
        return plain(player, "visibility." + switch (visibility) {
            case VISIBILITY_PRIVATE -> "private";
            case VISIBILITY_UNLISTED -> "unlisted";
            default -> "public";
        });
    }

    int hotbarSlot(String id, int fallback) {
        return Math.clamp(layout.getInt("hotbar." + id + ".slot", fallback), 0, 8);
    }

    ItemStack icon(String id, Material fallback, Component title, List<Component> lore) {
        ItemStack item = ItemStack.of(material(layout.getString("icons." + id), fallback));
        item.editMeta(meta -> {
            meta.itemName(title.decoration(TextDecoration.ITALIC, false));
            meta.lore(lore.stream().map(line -> line.decoration(TextDecoration.ITALIC, false)).toList());
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        });
        return item;
    }

    static Material material(String name, Material fallback) {
        Material candidate = name == null ? null : Material.matchMaterial(name);
        return candidate == null || !candidate.isItem() || candidate.isAir() ? fallback : candidate;
    }

    void open(Player player, Screen screen) {
        forgetDialog(player);
        api.menus().open(player, screen);
    }

    void forgetDialog(Player player) {
        dialogs.remove(player.getUniqueId());
    }

    void purchaseConfirmation(Player player, Component title, List<Component> body, String confirmKey,
                              Runnable accept, Runnable back) {
        UUID viewer = player.getUniqueId();
        Object token = new Object();
        if (BedrockScreens.confirm(player, title, body, text(player, confirmKey), text(player, "dialog.back"), result -> {
            if (!dialogs.remove(viewer, token)) return;
            switch (result) {
                case 0 -> accept.run();
                case 1 -> back.run();
                case -2 -> purchaseChest(player, title, body, confirmKey, accept, back);
                default -> { }
            }
        })) {
            player.closeInventory();
            dialogs.put(viewer, token);
        } else if (BedrockScreens.isBedrock(player)) {
            purchaseChest(player, title, body, confirmKey, accept, back);
        } else {
            dialog(player, title, body, List.of(), confirmKey, ignored -> accept.run(), back);
        }
    }

    private void purchaseChest(Player player, Component title, List<Component> body, String confirmKey,
                               Runnable accept, Runnable back) {
        api.menus().open(player, new Menu(title, 3) {
            @Override protected void render(MenuView view) {
                view.set(11, icon("cancel", Material.ARROW, text(player, "dialog.back"), List.of()), ignored -> back.run());
                view.set(15, icon("confirm", Material.EMERALD, text(player, confirmKey), body), ignored -> {
                    view.close();
                    accept.run();
                });
            }
        });
    }

    void dialog(Player player, Component title, List<Component> body, List<DialogInput> inputs,
                Consumer<DialogResponseView> submit, Runnable back) {
        dialog(player, title, body, inputs, "dialog.apply", submit, back);
    }

    void dialog(Player player, Component title, List<Component> body, List<DialogInput> inputs,
                String confirmKey, Consumer<DialogResponseView> submit, Runnable back) {
        player.closeInventory();
        UUID viewer = player.getUniqueId();
        Object token = new Object();
        dialogs.put(viewer, token);
        DialogBase base = DialogBase.builder(title).pause(false).afterAction(DialogBase.DialogAfterAction.CLOSE)
            .body(body.stream().map(DialogBody::plainMessage).toList()).inputs(inputs).build();
        ActionButton accept = button(player, confirmKey, viewer, token, submit);
        ActionButton cancel = button(player, "dialog.back", viewer, token, answer -> back.run());
        player.showDialog(Dialog.create(factory -> factory.empty().base(base).type(DialogType.confirmation(accept, cancel))));
    }

    void textDialog(Player player, String key, String initial, int limit, Consumer<String> submit, Runnable back) {
        DialogInput input = DialogInput.text("value", text(player, key + ".label")).width(280)
            .initial(initial.substring(0, Math.min(initial.length(), limit))).maxLength(limit).build();
        dialog(player, text(player, key + ".title"), List.of(text(player, key + ".help")), List.of(input), answer -> {
            String value = answer.getText("value");
            if (value != null && value.length() <= limit) submit.accept(value);
        }, back);
    }

    DialogInput choice(String id, Component title, List<String> values, String initial, Function<String, Component> label) {
        String selected = values.contains(initial) ? initial : values.getFirst();
        return DialogInput.singleOption(id, title, values.stream()
            .map(value -> OptionEntry.create(value, label.apply(value), value.equals(selected))).toList()).width(280).build();
    }

    private ActionButton button(Player player, String label, UUID viewer, Object token, Consumer<DialogResponseView> apply) {
        Duration lifetime = Duration.ofSeconds(Math.clamp(layout.getLong("dialog-seconds", 120), 15, 600));
        return ActionButton.builder(text(player, label))
            .action(DialogAction.customClick((response, audience) -> {
                if (!(audience instanceof Player clicker) || !viewer.equals(clicker.getUniqueId())) return;
                plugin.main(() -> {
                    if (clicker.isOnline() && dialogs.remove(viewer, token)) apply.accept(response);
                });
            }, ClickCallback.Options.builder().uses(1).lifetime(lifetime).build())).build();
    }

    Screen screen(Player player, String id, Runnable back, Consumer<Screen> render) {
        return new Screen(player, id, back) {
            @Override void content(MenuView view) { render.accept(this); }
        };
    }

    <T> void load(Player player, String id, Runnable back, Supplier<CompletableFuture<T>> fetch,
                  BiConsumer<Screen, T> render) {
        open(player, new Screen(player, id, back) {
            private boolean started;
            private boolean failed;
            private T value;

            @Override public boolean formReady() { return failed || value != null; }

            @Override void content(MenuView view) {
                if (!started) {
                    started = true;
                    plugin.receive(player, fetch.get(), result -> {
                        value = result;
                        refresh();
                    }, error -> {
                        failed = true;
                        refresh();
                    });
                }
                if (failed) action("retry", 22, Material.REDSTONE, "nav.retry", () -> {
                    failed = false;
                    started = false;
                    refresh();
                });
                else if (value == null) notice(Material.CLOCK, "nav.loading");
                else render.accept(this, value);
            }
        });
    }

    abstract class Screen extends Menu {
        final Player player;
        private final String id;
        private final Runnable back;
        private MenuView rendered;
        private boolean active;

        Screen(Player player, String id, Runnable back) {
            super(text(player, "screen." + id), 6);
            this.player = player;
            this.id = id;
            this.back = back;
        }

        @Override public long refreshTicks() {
            return Math.max(5, layout.getLong("refresh-ticks", 10));
        }

        @Override public final boolean bedrockForm() { return BedrockScreens.menu(id); }

        @Override protected final void render(MenuView view) {
            rendered = view;
            active = true;
            for (int slot = 0; slot < 54; slot++) {
                if (slot < 9 || slot >= 45 || slot % 9 == 0 || slot % 9 == 8) view.set(slot, frame.clone());
            }
            if (back != null) action("back", 45, Material.ARROW, "nav.back", back);
            content(view);
        }

        @Override protected void onClose(Player viewer) {
            active = false;
        }

        abstract void content(MenuView view);

        boolean active() { return active; }

        void refresh() {
            if (active && rendered != null) rendered.refresh();
        }

        void action(String id, int slot, Material material, String key, Runnable click, String... values) {
            tile(id, slot, material, text(player, key), List.of(text(player, "help." + key, values)), click);
        }

        void tile(String id, int fallback, Material material, Component title, List<Component> lore, Runnable click) {
            int slot = Math.clamp(layout.getInt("slots." + this.id + "." + id, fallback), 0, 53);
            put(slot, id, material, title, lore, click);
        }

        void put(int slot, String id, Material material, Component title, List<Component> lore, Runnable click) {
            ItemStack icon = icon(id, material, title, lore);
            if (click == null) {
                rendered.set(slot, icon);
            } else {
                rendered.set(slot, icon, ignored -> {
                    sound(player, "click");
                    click.run();
                });
            }
        }

        void notice(Material material, String key, String... values) {
            tile("notice", 22, material, text(player, key, values), List.of(), null);
        }

        void pager(int page, Runnable prev, Runnable next) {
            if (prev != null) action("previous", 48, Material.ARROW, "nav.previous", prev);
            tile("page", 49, Material.PAPER, text(player, "nav.page", "page", Integer.toString(page)), List.of(), null);
            if (next != null) action("next", 50, Material.ARROW, "nav.next", next);
        }
    }

    private static ItemStack blankPane() {
        ItemStack pane = ItemStack.of(Material.BLACK_STAINED_GLASS_PANE);
        pane.editMeta(meta -> meta.itemName(Component.empty()));
        return pane;
    }
}
