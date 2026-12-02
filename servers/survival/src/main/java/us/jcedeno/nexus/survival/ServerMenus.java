package us.jcedeno.nexus.survival;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.ban.BanListType;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.gui.Dialogs;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.core.item.ItemBuilder;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.core.scheduler.Schedulers;

/**
 * The {@code /server} menus. Owners and admins manage settings, local bans and sleep here. The
 * roster of a managed world is shown read-only, because only a player-bound session in the lobby
 * or on the web dashboard can change members and admins.
 */
final class ServerMenus {
    private static final int PAGE_SIZE = 36;
    private final SurvivalPlugin plugin;
    private final ServerDirectory directory;

    ServerMenus(SurvivalPlugin plugin) {
        this.plugin = plugin;
        directory = plugin.directory;
    }

    private void screen(Player p, String title, int rows, long ticks, Consumer<MenuView> render) {
        plugin.api.menus().open(p, new Menu(plugin.msg(p, title), rows) {
            @Override protected void render(MenuView view) { render.accept(view); }
            @Override public long refreshTicks() { return ticks; }
        });
    }

    private void tile(MenuView v, int slot, Material icon, String key, Runnable click, Component... lore) {
        var item = ItemBuilder.of(icon).name(plugin.msg(v.viewer(), key)).lore(List.of(lore)).build();
        v.set(slot, item, click == null ? null : ignored -> click.run());
    }

    private Component detail(Player p, String key, Object value) { return plugin.msg(p, key, "value", value); }
    private Component value(Player p, String value) {
        return value == null || value.isBlank() ? plugin.msg(p, "unknown") : detail(p, "value", value);
    }

    void home(Player p) {
        screen(p, "home", 4, 40, v -> {
            var server = directory.display();
            var heap = Runtime.getRuntime();
            String ticks = String.format(Locale.ROOT, "%.1f / %.1f", Bukkit.getTPS()[0], Bukkit.getAverageTickTime());
            String memory = ((heap.totalMemory() - heap.freeMemory()) >> 20) + " / " + (heap.maxMemory() >> 20);
            tile(v, 10, Material.GRASS_BLOCK, "info", null, value(p, server.getDisplayName()),
                detail(p, "players", Bukkit.getOnlinePlayers().size() + " / " + Bukkit.getMaxPlayers()),
                detail(p, "uptime", ManagementFactory.getRuntimeMXBean().getUptime() / 60000),
                detail(p, "ticks", ticks), detail(p, "heap", memory),
                sleepEta(p));
            tile(v, 12, Material.COMPASS, "invite", () -> {
                String host = directory.hostname();
                if (host.isBlank()) { plugin.notice(p, "unknown"); return; }
                p.closeInventory();
                p.sendMessage(detail(p, "copy", host).clickEvent(ClickEvent.copyToClipboard(host)));
            }, value(p, directory.hostname()));
            tile(v, 14, Material.ENDER_CHEST, "backups",
                plugin.hosting != null && plugin.owner(p) ? () -> hostingLink(p, "backups") : null, snapshot(p),
                plugin.msg(p, plugin.api.standalone() ? "local-world" : "backup-policy"));
            String plan = directory.plan();
            boolean dashboardConfigured = httpsUrl("dashboard-url").isPresent();
            boolean paused = PlanPause.marks(directory.confirmed());
            var planLore = new ArrayList<Component>();
            if (!plan.isBlank()) planLore.add(value(p, plan));
            if (paused) planLore.add(plugin.msg(p, "plan-paused"));
            planLore.add(plugin.msg(p, dashboardConfigured ? "upgrade" : "no-dashboard"));
            tile(v, 16, paused ? Material.BARRIER : Material.EMERALD, "plan", dashboardConfigured ? () -> dashboard(p) : null,
                planLore.toArray(Component[]::new));
            if (plugin.admin(p)) {
                tile(v, 20, Material.COMPARATOR, "settings", () -> settings(p));
                tile(v, 24, Material.IRON_BARS, "bans", () -> roster(p, true, 0));
                if (plugin.hosting != null) {
                    tile(v, 28, Material.COMMAND_BLOCK, "host-console", () -> console(p));
                    if (plugin.owner(p)) {
                        tile(v, 30, Material.BOOKSHELF, "host-plugins", () -> hostingLink(p, "plugins"));
                        tile(v, 32, Material.CHEST, "host-upload", () -> hostingLink(p, "upload"));
                    }
                }
                if (!plugin.api.standalone() && !plugin.api.status().drainRequested()) tile(v, 31, Material.RED_BED, "sleep", () ->
                    confirm(p, "sleep", "sleep-confirm", () -> directory.sleep(p)));
            }
            if (viewsMembers(p)) {
                tile(v, 22, Material.PLAYER_HEAD, "members", () -> roster(p, false, 0));
            }
        });
    }

    private void hostingLink(Player p, String tab) {
        if (!plugin.owner(p)) return;
        Optional<URI> url = httpsUrl("members-url").or(() -> httpsUrl("dashboard-url"));
        if (url.isEmpty()) {
            plugin.notice(p, "no-dashboard");
            return;
        }
        String id = URLEncoder.encode(directory.confirmed().getId(), StandardCharsets.UTF_8);
        URI target = url.get().resolve("/servers/" + id + "/hosting/" + tab);
        p.closeInventory();
        p.sendMessage(plugin.msg(p, "host-open").clickEvent(ClickEvent.openUrl(target.toASCIIString())));
    }

    private void console(Player p) {
        if (!plugin.admin(p) || plugin.hosting == null) return;
        var tail = new ConsoleTail();
        screen(p, "host-console", 3, 40, v -> {
            if (!plugin.admin(p)) {
                p.closeInventory();
                return;
            }
            if (!tail.loading) {
                tail.loading = true;
                Schedulers.onMain(plugin, plugin.hosting.logs(p, tail.cursor), (reply, error) -> {
                    tail.loading = false;
                    tail.failed = error != null;
                    if (error != null) {
                        tail.lines.clear();
                        tail.cursor = "";
                        return;
                    }
                    if (!tail.cursor.split(":", 2)[0].equals(reply.getCursor().split(":", 2)[0])) tail.lines.clear();
                    tail.cursor = reply.getCursor();
                    tail.lines.addAll(reply.getLinesList());
                    if (tail.lines.size() > 8) tail.lines.subList(0, tail.lines.size() - 8).clear();
                });
            }
            var recent = tail.lines.stream().map(line -> value(p, line.substring(0, Math.min(150, line.length())))).toList();
            tile(v, 11, Material.PAPER, "host-logs", null, recent.isEmpty()
                ? new Component[]{plugin.msg(p, tail.failed ? "host-console-unavailable" : "host-logs-waiting")}
                : recent.toArray(Component[]::new));
            tile(v, 15, Material.OAK_SIGN, "host-command", () -> text(p, "host-command", "", 128, command -> {
                if (!plugin.admin(p)) return;
                Schedulers.onMain(plugin, plugin.hosting.command(p, command.strip()), (reply, error) -> {
                    if (p.isOnline()) plugin.notice(p, error == null ? "host-command-sent" : "host-command-denied");
                });
            }));
            tile(v, 22, Material.ARROW, "host-back", () -> home(p));
        });
    }

    private static final class ConsoleTail {
        final List<String> lines = new ArrayList<>();
        String cursor = "";
        boolean loading;
        boolean failed;
    }

    private Component sleepEta(Player p) {
        if (plugin.api.status().drainRequested()) return plugin.msg(p, "draining");
        if (plugin.api.standalone() || plugin.idleSeconds <= 0) return plugin.msg(p, "no-sleep");
        return detail(p, "eta", plugin.duration(p, plugin.idleSeconds));
    }

    private Component snapshot(Player p) {
        String reference = System.getenv("NEXUS_LAST_SNAPSHOT");
        if (reference == null || reference.isBlank()) reference = plugin.api.context().settings().get("nexus.jcedeno.us/last-snapshot");
        if (reference == null || reference.isBlank()) return plugin.msg(p, "no-snapshot");
        if (reference.startsWith("{")) {
            try {
                var object = com.google.protobuf.Struct.newBuilder();
                com.google.protobuf.util.JsonFormat.parser().merge(reference, object);
                String time = object.getFieldsOrDefault("time", com.google.protobuf.Value.getDefaultInstance()).getStringValue();
                reference = time.isBlank() ? object.getFieldsOrDefault("key", com.google.protobuf.Value.getDefaultInstance()).getStringValue() : time;
            } catch (com.google.protobuf.InvalidProtocolBufferException ignored) { return plugin.msg(p, "no-snapshot"); }
        }
        return reference.isBlank() ? plugin.msg(p, "no-snapshot") : detail(p, "snapshot", reference);
    }

    private Optional<URI> httpsUrl(String key) {
        return httpsUrl(plugin.getConfig().getString(key, ""), directory.confirmed().getId());
    }

    /**
     * Parses a configured HTTPS link, replacing {@code {id}} with the URL-encoded server ID. Anything
     * that is not an absolute HTTPS URL counts as unconfigured, so chat never offers another scheme.
     */
    static Optional<URI> httpsUrl(String configured, String serverId) {
        if (configured == null) return Optional.empty();
        try {
            URI url = URI.create(configured.strip().replace("{id}", URLEncoder.encode(serverId, StandardCharsets.UTF_8)));
            if ("https".equalsIgnoreCase(url.getScheme()) && url.getHost() != null) return Optional.of(url);
        } catch (IllegalArgumentException ignored) { /* Invalid URL is treated as unconfigured. */ }
        return Optional.empty();
    }

    private void dashboard(Player p) {
        httpsUrl("dashboard-url").ifPresent(url -> {
            p.closeInventory();
            p.sendMessage(plugin.msg(p, "upgrade").clickEvent(ClickEvent.openUrl(url.toASCIIString())));
        });
    }

    private void settings(Player p) {
        if (!plugin.admin(p)) return;
        screen(p, "settings", 4, 20, v -> {
            if (!plugin.admin(p)) return;
            var current = directory.display();
            tile(v, 1, Material.OAK_SIGN, "motd", () -> text(p, "motd", current.getMotd(), 256,
                s -> directory.edit(p, ServerEdit.by(current.getId(), p.getUniqueId()).setMotd(s).build(), null, null)),
                value(p, current.getMotd()));
            var visibility = current.getVisibility().name().toLowerCase(Locale.ROOT).replace("visibility_", "");
            tile(v, 3, Material.SPYGLASS, "visibility", () -> choice(p, "visibility", List.of("public", "unlisted", "private"),
                visibility, s -> directory.edit(p, ServerEdit.by(current.getId(), p.getUniqueId())
                    .setVisibility(ServerEdit.visibility(s)).build(), null, null)), plugin.msg(p, "choices." + visibility));
            tile(v, 5, Material.IRON_SWORD, "difficulty", () -> choice(p, "difficulty", List.of("peaceful", "easy", "normal", "hard"),
                plugin.world.value("difficulty"), s -> local(p, "difficulty", s)), plugin.msg(p, "choices." + plugin.world.value("difficulty")));
            tile(v, 7, Material.OAK_FENCE, "border", () -> integer(p, "border", 1, 59999968), value(p, plugin.world.value("border")));
            tile(v, 10, Material.BEACON, "spawn", () -> integer(p, "spawn", 0, 4096), value(p, plugin.world.value("spawn")));
            List<Material> icons = List.of(Material.SHIELD, Material.TNT, Material.FLINT_AND_STEEL, Material.CREEPER_HEAD,
                Material.CHEST, Material.CLOCK, Material.WRITABLE_BOOK, Material.PAPER);
            for (int i = 0; i < WorldOptions.TOGGLES.size(); i++) {
                String key = WorldOptions.TOGGLES.get(i);
                tile(v, 12 + i, icons.get(i), key, () -> local(p, key, String.valueOf(!Boolean.parseBoolean(plugin.world.value(key)))),
                    plugin.msg(p, Boolean.parseBoolean(plugin.world.value(key)) ? "on" : "off"));
            }
            tile(v, 31, Material.ARROW, "back", () -> home(p));
        });
    }

    private void local(Player p, String key, String value) {
        if (!plugin.admin(p)) return;
        plugin.world.set(key, value);
        plugin.notice(p, "saved");
    }

    private void integer(Player p, String key, int min, int max) {
        text(p, key, plugin.world.value(key), 9, input -> {
            try {
                int value = Integer.parseInt(input.strip());
                if (value >= min && value <= max) { local(p, key, Integer.toString(value)); return; }
            } catch (NumberFormatException ignored) { /* Show bounds below. */ }
            p.sendMessage(plugin.msg(p, "range", "min", min, "max", max));
        });
    }

    private void text(Player p, String key, String initial, int max, Consumer<String> apply) {
        var title = plugin.msg(p, key);
        reply(p, plugin.api.dialogs().text(p, title, title, initial.substring(0, Math.min(initial.length(), max)), max), apply);
    }

    private void choice(Player p, String key, List<String> options, String initial, Consumer<String> apply) {
        var title = plugin.msg(p, key);
        var choices = options.stream().map(s -> new Dialogs.Choice(s, plugin.msg(p, "choices." + s))).toList();
        reply(p, plugin.api.dialogs().singleChoice(p, title, title, choices, options.contains(initial) ? initial : null), apply);
    }

    private <T> void reply(Player p, CompletableFuture<Optional<T>> future, Consumer<T> apply) {
        Schedulers.onMain(plugin, future, (response, error) -> {
            if (!p.isOnline()) return;
            if (error != null) plugin.notice(p, "input-error");
            else response.ifPresent(apply);
        });
    }

    private void confirm(Player p, String title, String body, Runnable apply) {
        Schedulers.onMain(plugin, plugin.api.dialogs().confirm(p, plugin.msg(p, title), plugin.msg(p, body)), (ok, error) -> {
            if (error == null && ok && p.isOnline()) apply.run();
        });
    }

    private record Entry(UUID id, String name) {}

    private List<Entry> entries(boolean bans) {
        var entries = new ArrayList<Entry>();
        if (bans) {
            for (var entry : Bukkit.getBanList(BanListType.PROFILE).getEntries()) {
                if (entry.getBanTarget() instanceof PlayerProfile profile) entries.add(new Entry(profile.getId(), profile.getName()));
            }
        } else {
            for (String member : directory.confirmed().getMemberUuidsList()) {
                try {
                    UUID id = UUID.fromString(member);
                    entries.add(new Entry(id, directory.memberName(id)));
                } catch (IllegalArgumentException ignored) { /* Ignore invalid directory entries. */ }
            }
        }
        entries.removeIf(row -> row.id() == null);
        entries.sort(Comparator.comparing(row -> row.name() == null ? row.id().toString() : row.name(), String.CASE_INSENSITIVE_ORDER));
        return entries;
    }

    /** A standalone roster is edited here by its owner. A managed roster is read-only for owners and admins. */
    private boolean viewsMembers(Player p) {
        return plugin.api.standalone() ? plugin.owner(p) : plugin.admin(p);
    }

    private void roster(Player p, boolean bans, int page) {
        if (!(bans ? plugin.admin(p) : viewsMembers(p))) return;
        boolean editable = bans || plugin.api.standalone();
        screen(p, bans ? "bans" : "members", 5, 40, v -> {
            if (!(bans ? plugin.admin(p) : viewsMembers(p))) return;
            var entries = entries(bans);
            int start = Math.min(page, Math.max(0, entries.size() - 1) / PAGE_SIZE) * PAGE_SIZE;
            for (int i = start; i < Math.min(start + PAGE_SIZE, entries.size()); i++) {
                var row = entries.get(i);
                var name = row.name() == null ? row.id().toString() : row.name();
                var icon = ItemBuilder.of(bans ? Material.IRON_BARS : Material.PLAYER_HEAD)
                    .name(value(p, name)).lore(List.of(plugin.msg(p, bans ? "pardon" : "choices." +
                        directory.roles().of(row.id()).name().toLowerCase(Locale.ROOT)))).build();
                v.set(i - start, icon, !editable ? null : ignored -> {
                    if (bans) confirm(p, "pardon", "pardon-confirm", () -> {
                        plugin.moderation.pardon(p, Bukkit.createProfile(row.id(), row.name()));
                        roster(p, true, page);
                    });
                    else role(p, row.id(), row.name());
                });
            }
            if (entries.isEmpty()) tile(v, 13, Material.PAPER, bans ? "no-bans" : "no-members", null);
            if (start > 0) tile(v, 36, Material.ARROW, "previous", () -> roster(p, bans, start / PAGE_SIZE - 1));
            if (editable) {
                tile(v, 39, Material.OAK_SIGN, bans ? "ban-name" : "member-name", () ->
                    text(p, "username", "", 16, name -> plugin.moderation.lookup(p, name, profile -> {
                        if (bans) ban(p, profile);
                        else role(p, profile.getId(), profile.getName());
                    })));
            } else if (plugin.owner(p)) {
                var lore = new ArrayList<Component>(List.of(plugin.msg(p, "manage-lobby")));
                if (httpsUrl("members-url").isPresent()) lore.add(plugin.msg(p, "manage-web-hint"));
                int pending = directory.pendingLegacyAdmins();
                if (pending > 0) lore.add(detail(p, "legacy-admins", pending));
                tile(v, 39, Material.WRITABLE_BOOK, "manage-members", () -> manageElsewhere(p), lore.toArray(Component[]::new));
            } else {
                tile(v, 39, Material.BOOK, "members-readonly", null, plugin.msg(p, "owner-manages"));
            }
            tile(v, 41, Material.OAK_DOOR, "back", () -> home(p));
            if (start + PAGE_SIZE < entries.size()) tile(v, 44, Material.ARROW, "next", () -> roster(p, bans, start / PAGE_SIZE + 1));
        });
    }

    /** Tells the owner of a managed world where members and admins are changed. */
    private void manageElsewhere(Player p) {
        if (!plugin.owner(p)) return;
        p.closeInventory();
        p.sendMessage(plugin.msg(p, "manage-lobby"));
        httpsUrl("members-url").ifPresent(url ->
            p.sendMessage(plugin.msg(p, "manage-web").clickEvent(ClickEvent.openUrl(url.toASCIIString()))));
    }

    /** Standalone only: the owner chooses a local role for a profile. */
    private void role(Player p, UUID target, String name) {
        if (!plugin.owner(p) || !plugin.api.standalone()) return;
        if (p.getUniqueId().equals(target)) { plugin.notice(p, "immutable-owner"); return; }
        var current = directory.roles().of(target);
        List<String> choices = current == Roles.Role.VISITOR ? List.of("member", "visitor") : List.of("member", "admin", "visitor");
        choice(p, "role", choices, current.name().toLowerCase(Locale.ROOT), choice -> {
            if (!plugin.owner(p) || !plugin.api.standalone()) return;
            var desired = Roles.Role.valueOf(choice.toUpperCase(Locale.ROOT));
            var latest = directory.roles().of(target);
            if (desired == Roles.Role.ADMIN && latest == Roles.Role.VISITOR) {
                plugin.notice(p, "admin-needs-member");
            } else if (desired != latest) {
                var request = ServerEdit.membership(directory.confirmed(), p.getUniqueId(), target, desired);
                directory.edit(p, request, target, name);
            }
            roster(p, false, 0);
        });
    }

    private void ban(Player p, PlayerProfile profile) {
        var denial = plugin.moderation.denial(p, profile.getId());
        if (denial.isPresent()) { p.sendMessage(plugin.msg(p, denial.get())); return; }
        text(p, "ban-reason", "", WorldModeration.MAX_REASON, reason -> {
            plugin.moderation.ban(p, profile, reason);
            roster(p, true, 0);
        });
    }
}
