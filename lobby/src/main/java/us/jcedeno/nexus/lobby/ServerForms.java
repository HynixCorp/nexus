package us.jcedeno.nexus.lobby;

import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.proto.v1.*;

/** Template discovery and native create/edit forms generated from the published schema. */
final class ServerForms {
    private static final int NAME_LIMIT = 48;
    private static final String AUTO_REGION = "auto";
    private static final List<String> VISIBILITIES = List.of("public", "unlisted", "private");
    private final LobbyPlugin plugin;
    private final LobbyUi ui;

    ServerForms(LobbyPlugin plugin) {
        this.plugin = plugin;
        ui = plugin.ui;
    }

    void templates(Player player, boolean onlyGames, Runnable back) {
        ui.load(player, "templates", back, () -> plugin.backend.rpc().listTemplates(ListTemplatesRequest.newBuilder()
            .setViewerUuid(LobbyPlayers.id(player)).setPlayerCreatableOnly(true).build()), (screen, result) -> {
                List<Template> entries = result.getTemplatesList().stream().filter(Template::getPlayerCreatable)
                    .filter(template -> !onlyGames || template.getKind() == ServerKind.SERVER_KIND_CUSTOM_GAME).toList();
                renderTemplates(player, screen, entries, onlyGames, back, 0);
            });
    }

    private void renderTemplates(Player player, LobbyUi.Screen screen, List<Template> entries, boolean onlyGames,
                                 Runnable back, int page) {
        List<Template> current = DirectoryQuery.slice(entries, page, LobbyUi.GRID.size());
        if (current.isEmpty()) screen.notice(Material.BARRIER, "template.empty");
        for (int i = 0; i < current.size(); i++) {
            Template template = current.get(i);
            List<Component> lore = new ArrayList<>();
            if (!template.getDescription().isBlank()) lore.add(Component.text(template.getDescription()));
            lore.add(ui.text(player, "template.slots", "max", Integer.toString(template.getDefaultMaxPlayers())));
            if (!template.getRequiredPlan().isBlank()) {
                lore.add(ui.text(player, "template.plan", "plan", LobbyUi.label(template.getRequiredPlan())));
            }
            int slot = current.size() <= 7 ? 19 + i : LobbyUi.GRID.get(i);
            screen.tile("template-" + template.getId(), slot, LobbyUi.material(template.getIcon(), Material.WRITABLE_BOOK),
                ui.text(player, "template.name", "template", template.getDisplayName()), lore,
                () -> create(player, template, () -> templates(player, onlyGames, back), Draft.initial(template)));
        }
        if (entries.size() > LobbyUi.GRID.size()) {
            screen.pager(page + 1, page > 0 ? () -> templatePage(player, entries, onlyGames, back, page - 1) : null,
                (page + 1) * LobbyUi.GRID.size() < entries.size()
                    ? () -> templatePage(player, entries, onlyGames, back, page + 1) : null);
        }
    }

    private void templatePage(Player player, List<Template> entries, boolean onlyGames, Runnable back, int page) {
        ui.open(player, ui.screen(player, "templates", back, screen -> renderTemplates(player, screen, entries, onlyGames, back, page)));
    }

    void settings(Player player, Server server, LobbyUi.Screen origin, Runnable back) {
        plugin.receive(player, plugin.backend.rpc().listTemplates(ListTemplatesRequest.newBuilder()
            .setViewerUuid(LobbyPlayers.id(player)).build()), response -> {
                if (!origin.active()) return;
                Optional<Template> template = response.getTemplatesList().stream()
                    .filter(value -> value.getId().equals(server.getTemplateId())).findFirst();
                if (template.isEmpty() || template.get().getOptionsCount() == 0) {
                    ui.say(player, "template.no-settings");
                    return;
                }
                TemplateForm base = model(player, template.get(), server.getSettingsMap());
                if (base == null) return;
                Map<String, String> original = base.read(ignored -> null);
                edit(player, server, template.get(), original, original, back);
            }, error -> plugin.error(player, error));
    }

    private record Draft(String name, String visibility, String region, Map<String, String> settings) {
        static Draft initial(Template template) {
            return new Draft("", template.getKind() == ServerKind.SERVER_KIND_CUSTOM_GAME ? "private" : "public",
                AUTO_REGION, Map.of());
        }
    }

    private void create(Player player, Template template, Runnable back, Draft draft) {
        TemplateForm form = model(player, template, draft.settings());
        if (form == null) return;
        List<DialogInput> inputs = new ArrayList<>();
        inputs.add(DialogInput.text("name", ui.text(player, "template.server-name")).width(280)
            .initial(draft.name()).maxLength(NAME_LIMIT).build());
        inputs.add(visibilityInput(player, draft.visibility()));
        List<String> regions = new ArrayList<>(List.of(AUTO_REGION));
        plugin.getConfig().getStringList("regions").stream().filter(region -> !region.isBlank()).distinct()
            .filter(region -> !region.equals(AUTO_REGION)).forEach(regions::add);
        inputs.add(ui.choice("region", ui.text(player, "template.region"), regions, draft.region(), id ->
            id.equals(AUTO_REGION) ? ui.text(player, "template.auto-region") : Component.text(id)));
        addOptions(player, form, inputs);
        List<Component> help = instructions(player, form);
        help.addFirst(ui.text(player, "template.create-help", "template", template.getDisplayName()));
        ui.dialog(player, ui.text(player, "screen.create"), help, inputs, response -> {
            String name = Optional.ofNullable(response.getText("name")).orElse("").strip();
            String visibility = Optional.ofNullable(response.getText("visibility")).orElse(draft.visibility());
            String region = Optional.ofNullable(response.getText("region")).orElse(draft.region());
            Map<String, String> options = read(player, form, response);
            Draft retry = new Draft(name.substring(0, Math.min(name.length(), NAME_LIMIT)), visibility, region,
                options == null ? draft.settings() : options);
            if (name.isBlank() || name.length() > NAME_LIMIT || !VISIBILITIES.contains(visibility) || !regions.contains(region)) {
                ui.say(player, "template.invalid-name");
                create(player, template, back, retry);
                return;
            }
            if (options == null) {
                create(player, template, back, retry);
                return;
            }
            CreateServerRequest request = CreateServerRequest.newBuilder().setActorUuid(LobbyPlayers.id(player))
                .setTemplateId(template.getId()).setDisplayName(name).setVisibility(visibility(visibility))
                .setRegion(region.equals(AUTO_REGION) ? "" : region).putAllSettings(options).build();
            mutateFromDialog(player, "create", () -> plugin.backend.rpc().createServer(request), server -> {
                plugin.players.refreshProfile(player);
                plugin.transfers.created(player, server, back);
            }, () -> create(player, template, back, retry), back);
        }, back);
    }

    private void edit(Player player, Server server, Template template, Map<String, String> original,
                      Map<String, String> values, Runnable back) {
        TemplateForm form = model(player, template, values);
        if (form == null) return;
        List<DialogInput> inputs = new ArrayList<>();
        addOptions(player, form, inputs);
        ui.dialog(player, ui.text(player, "screen.settings"), instructions(player, form), inputs, response -> {
            Map<String, String> settings = read(player, form, response);
            if (settings == null) {
                edit(player, server, template, original, values, back);
                return;
            }
            Map<String, String> changed = new java.util.LinkedHashMap<>(settings);
            changed.entrySet().removeIf(setting -> setting.getValue().equals(original.get(setting.getKey())));
            if (changed.isEmpty()) {
                back.run();
                return;
            }
            var request = UpdateServerRequest.newBuilder().setId(server.getId()).setActorUuid(LobbyPlayers.id(player))
                .putAllSettings(changed).build();
            mutateFromDialog(player, "settings", () -> plugin.backend.rpc().updateServer(request), updated -> {
                ui.say(player, "server.saved");
                back.run();
            }, () -> edit(player, server, template, original, settings, back), back);
        }, back);
    }

    DialogInput visibilityInput(Player player, String initial) {
        return ui.choice("visibility", ui.text(player, "template.visibility"), VISIBILITIES, initial,
            value -> ui.text(player, "visibility." + value));
    }

    static Visibility visibility(String selection) {
        return switch (selection) {
            case "private" -> Visibility.VISIBILITY_PRIVATE;
            case "unlisted" -> Visibility.VISIBILITY_UNLISTED;
            case "public" -> Visibility.VISIBILITY_PUBLIC;
            default -> throw new IllegalArgumentException("Unknown visibility");
        };
    }

    private TemplateForm model(Player player, Template template, Map<String, String> values) {
        try {
            return new TemplateForm(template, values);
        } catch (TemplateForm.InvalidOption error) {
            ui.say(player, "template.bad-schema", "option", error.getMessage());
            return null;
        }
    }

    private List<Component> instructions(Player player, TemplateForm form) {
        List<Component> help = new ArrayList<>();
        for (TemplateForm.Option option : form.options()) {
            if (!option.schema().getDescription().isBlank()) {
                String label = option.schema().getDisplayName().isBlank() ? option.schema().getKey() : option.schema().getDisplayName();
                help.add(ui.text(player, "template.option-help", "option", label, "description", option.schema().getDescription()));
            }
        }
        return help;
    }

    private void addOptions(Player player, TemplateForm form, List<DialogInput> inputs) {
        for (TemplateForm.Option option : form.options()) {
            for (TemplateForm.Field field : option.fields()) {
                Component label = Component.text(field.label());
                if (field.type() == TemplateForm.Type.MULTIPLE) {
                    String group = option.schema().getDisplayName().isBlank() ? option.schema().getKey() : option.schema().getDisplayName();
                    label = ui.text(player, "template.multi", "option", group, "choice", field.label());
                }
                inputs.add(switch (field.type()) {
                    case BOOLEAN, MULTIPLE -> DialogInput.bool(field.id(), label).initial(Boolean.parseBoolean(field.initial())).build();
                    case CHOICE -> ui.choice(field.id(), label, field.choices(), field.initial(), Component::text);
                    case INTEGER -> slider(field)
                        ? DialogInput.numberRange(field.id(), label, field.min(), field.max()).initial(Float.valueOf(field.initial()))
                            .width(280).step(1f).build()
                        : textInput(field, label, 11);
                    case TEXT -> textInput(field, label, TemplateForm.TEXT_LIMIT);
                });
            }
        }
    }

    private static DialogInput textInput(TemplateForm.Field field, Component label, int maxLength) {
        return DialogInput.text(field.id(), label).initial(field.initial()).maxLength(maxLength).width(280).build();
    }

    private static boolean slider(TemplateForm.Field field) {
        return field.min() < field.max() && field.min() >= -16_777_216 && field.max() <= 16_777_216;
    }

    private Map<String, String> read(Player player, TemplateForm form, DialogResponseView answer) {
        try {
            return form.read(field -> switch (field.type()) {
                case BOOLEAN, MULTIPLE -> Optional.ofNullable(answer.getBoolean(field.id())).map(Object::toString).orElse(null);
                case INTEGER -> {
                    if (!slider(field)) yield answer.getText(field.id());
                    Float value = answer.getFloat(field.id());
                    if (value == null) yield null;
                    if (!Float.isFinite(value) || value != Math.rint(value)) throw new TemplateForm.InvalidOption(field.label());
                    yield Integer.toString(value.intValue());
                }
                default -> answer.getText(field.id());
            });
        } catch (TemplateForm.InvalidOption error) {
            ui.say(player, "template.invalid-field", "option", error.getMessage());
            return null;
        }
    }

    private <T> void mutateFromDialog(Player player, String id, java.util.function.Supplier<java.util.concurrent.CompletableFuture<T>> call,
                                      java.util.function.Consumer<T> success, Runnable retry, Runnable back) {
        LobbyUi.Screen processing = ui.screen(player, id, back, screen -> screen.notice(Material.CLOCK, "nav.working"));
        ui.open(player, processing);
        if (!plugin.mutate(player, call, result -> {
            if (processing.active()) success.accept(result);
            else ui.say(player, "server.saved");
        }, error -> {
            plugin.error(player, error);
            if (processing.active()) retry.run();
        })) back.run();
    }
}
