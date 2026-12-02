package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.ServerPhase.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.proto.v1.*;

/** Personal server actions and owner-managed membership. */
final class ServerManagement {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;

    ServerManagement(LobbyPlugin plugin) {
        this.plugin = plugin;
        ui = plugin.ui;
    }

    void open(Player player, String id, Runnable back) {
        int revision = plugin.network.directoryRevision();
        ui.load(player, "manage", back, () -> plugin.backend.rpc().getServer(id), (screen, initial) -> {
            Server server = plugin.network.server(initial, revision);
            if (server.getPhase() == SERVER_PHASE_TERMINATED) {
                screen.notice(Material.BARRIER, "transfer.ended", "server", server.getDisplayName());
                return;
            }
            ServerAccess role = ServerAccess.of(server, LobbyPlayers.id(player));
            if (role == ServerAccess.GUEST) {
                screen.notice(Material.BARRIER, "error.permission");
                return;
            }
            Runnable reopen = () -> open(player, id, back);
            screen.tile("summary", 13, plugin.directory.serverIcon(server), plugin.directory.serverTitle(player, server),
                plugin.directory.lore(player, server, true), null);
            if (PlanPause.marks(server)) {
                screen.action("paused", 4, Material.EMERALD, "server.paused.options", () -> plugin.paused(player, server));
            }
            screen.action("join", 20, Material.ENDER_PEARL, "server.join", () -> plugin.transfers.join(player, server, reopen));
            String address = plugin.transfers.address(server);
            if (!address.isBlank()) screen.action("address", 21, Material.NAME_TAG, "server.address", () ->
                copy(player, "server.copy", address), "host", address);
            if (ServerAccess.acceptsGuests(server)) screen.action("invite", 32, Material.TRIPWIRE_HOOK, "server.invite", () ->
                copy(player, "server.invite-copy", id));
            if (!role.managesServer()) return;
            boolean delegated = role == ServerAccess.ADMIN;
            if (server.getPhase() == SERVER_PHASE_HIBERNATED || server.getPhase() == SERVER_PHASE_FAILED) {
                screen.action("start", 22, Material.LIME_DYE, "server.start", () -> execute(player, screen, () ->
                    plugin.backend.rpc().startServer(StartServerRequest.newBuilder().setActorUuid(LobbyPlayers.id(player))
                        .setId(id).setReason("lobby-manager-start").build()), reopen, false, server));
            } else if (server.getPhase() == SERVER_PHASE_READY || server.getPhase() == SERVER_PHASE_STARTING) {
                screen.action("stop", 22, Material.RED_DYE, server.getKind() == ServerKind.SERVER_KIND_PERSISTENT
                    ? "server.stop" : "server.end", () -> execute(player, screen, () ->
                    plugin.backend.rpc().stopServer(StopServerRequest.newBuilder().setActorUuid(LobbyPlayers.id(player))
                        .setId(id).setReason("lobby-manager-stop").build()), reopen, delegated, server));
            }
            screen.action("visibility", 29, Material.SPYGLASS, "server.visibility", () -> visibility(player, server, reopen, delegated),
                "visibility", ui.visibility(player, server.getVisibility()));
            screen.action("motd", 30, Material.WRITABLE_BOOK, "server.set-motd", () ->
                ui.textDialog(player, "manage.motd", server.getMotd(), 160, text ->
                    edit(player, request(player, server).setMotd(text.strip()), reopen, delegated), reopen));
            if (server.getKind() == ServerKind.SERVER_KIND_PERSISTENT) {
                var dashboard = LobbyLink.dashboard(plugin.getConfig().getString("link.dashboard-url", ""));
                if (dashboard != null) {
                    var target = dashboard.resolve("/servers/" + server.getId() + "/hosting/" + (delegated ? "console" : "plugins"));
                    screen.action("hosting", 28, Material.COMMAND_BLOCK, "server.hosting-tools", () -> {
                        player.closeInventory();
                        player.sendMessage(ui.text(player, "server.hosting-open").clickEvent(ClickEvent.openUrl(target.toASCIIString())));
                    });
                }
            }
            if (delegated) return;
            screen.action("settings", 23, Material.COMPARATOR, "server.settings",
                () -> plugin.forms.settings(player, server, screen, reopen));
            screen.action("members", 24, Material.PLAYER_HEAD, "server.members", () -> members(player, server, reopen, 0));
            screen.action("domain", 31, Material.MAP, "server.domain", () -> domains(player, server, reopen));
            screen.action("delete", 33, Material.TNT, "server.delete", () -> delete(player, server, reopen, back));
        });
    }

    private void visibility(Player player, Server server, Runnable back, boolean delegated) {
        String current = switch (server.getVisibility()) {
            case VISIBILITY_PRIVATE -> "private";
            case VISIBILITY_UNLISTED -> "unlisted";
            default -> "public";
        };
        ui.dialog(player, ui.text(player, "server.visibility"), List.of(ui.text(player, "manage.visibility.help")),
            List.of(plugin.forms.visibilityInput(player, current)), response -> {
                String selection = response.getText("visibility");
                if (!List.of("public", "unlisted", "private").contains(java.util.Objects.toString(selection, ""))) {
                    back.run();
                    return;
                }
                edit(player, request(player, server).setVisibility(ServerForms.visibility(selection)), back, delegated);
            }, back);
    }

    /**
     * Verified custom domains, the server's pending claims with their remaining lease, the claim rules, and
     * the entry point for claiming or renewing a hostname. The server is read again because directory
     * updates never carry pending claims.
     */
    private void domains(Player player, Server server, Runnable back) {
        String hours = Integer.toString(leaseHours());
        ui.load(player, "domains", back, () -> plugin.backend.rpc().getServer(server.getId()), (screen, current) -> {
            Runnable reopen = () -> domains(player, current, back);
            screen.tile("rules", 4, Material.CLOCK, ui.text(player, "manage.domain.rules"), List.of(
                ui.text(player, "manage.domain.rule.lease", "hours", hours), ui.text(player, "manage.domain.rule.challenge"),
                ui.text(player, "manage.domain.rule.recheck"), ui.text(player, "manage.domain.rule.plan")), null);
            List<String> verified = CustomDomains.verified(current, plugin.transfers.address(current));
            List<PendingDomain> pending = current.getPendingDomainsList();
            if (verified.isEmpty() && pending.isEmpty()) screen.notice(Material.MAP, "manage.domain.none");
            int slot = 0;
            for (String host : verified) {
                if (slot >= LobbyUi.GRID.size()) break;
                screen.put(LobbyUi.GRID.get(slot++), "domain", Material.FILLED_MAP, ui.text(player, "manage.domain.active", "host", host),
                    List.of(ui.text(player, "manage.domain.active-help")), () -> copy(player, "server.copy", host));
            }
            Instant now = Instant.now();
            for (PendingDomain domain : pending) {
                if (slot >= LobbyUi.GRID.size()) break;
                CustomDomains.Claim state = CustomDomains.claim(domain);
                String host = domain.getHostname();
                List<Component> lore = new ArrayList<>();
                CustomDomains.hoursLeft(domain.getLeaseExpiresAt(), now).ifPresent(left ->
                    lore.add(ui.text(player, "manage.domain.lease-left", "hours", Long.toString(left))));
                lore.add(ui.text(player, "manage.domain.state-help." + state.key()));
                Runnable click = state == CustomDomains.Claim.PAUSED
                    ? () -> copy(player, "server.copy", host)
                    : () -> records(player, host, domain.getVerificationToken(), domain.getCnameTarget());
                screen.put(LobbyUi.GRID.get(slot++), "domain-" + state.key(), switch (state) {
                    case PENDING -> Material.PAPER;
                    case CHALLENGE -> Material.GOAT_HORN;
                    case PAUSED -> Material.MAP;
                }, ui.text(player, "manage.domain.state." + state.key(), "host", host), lore, click);
            }
            screen.action("add", 53, Material.LIME_DYE, "manage.domain.add", () -> claim(player, current, reopen));
        });
    }

    private void claim(Player player, Server server, Runnable reopen) {
        ui.textDialog(player, "manage.domain", "", 253, value -> {
            var host = CustomDomains.normalize(value);
            if (host.isEmpty()) {
                ui.say(player, "manage.domain.invalid");
                claim(player, server, reopen);
                return;
            }
            plugin.mutate(player, () -> plugin.backend.rpc().addCustomDomain(AddCustomDomainRequest.newBuilder()
                .setActorUuid(LobbyPlayers.id(player)).setId(server.getId()).setHostname(host.get()).build()),
                records -> {
                    claimed(player, server, host.get(), records);
                    reopen.run();
                }, error -> plugin.error(player, error));
            reopen.run();
        }, reopen);
    }

    /**
     * Explains the reply. A verified hostname has no lease: it either routes or is paused by the plan. An
     * unverified claim or a challenge gets its DNS records and the lease the control plane granted.
     */
    private void claimed(Player player, Server server, String host, AddCustomDomainResponse reply) {
        if (!reply.hasLeaseExpiresAt()) {
            ui.say(player, CustomDomains.routed(server, host) ? "manage.domain.verified" : "manage.domain.paused", "host", host);
            return;
        }
        records(player, host, reply.getVerificationToken(), reply.getCnameTarget());
        CustomDomains.hoursLeft(reply.getLeaseExpiresAt(), Instant.now()).ifPresent(left ->
            ui.say(player, "manage.domain.lease", "host", host, "hours", Long.toString(left)));
        if (reply.getChallenge()) ui.say(player, "manage.domain.challenge", "host", host);
    }

    /** Sends the two DNS records that prove a claim, each copyable. */
    private void records(Player player, String host, String token, String target) {
        ui.say(player, "manage.domain.instructions", "host", host);
        copy(player, "manage.domain.txt", token, "host", "_nexus-verify." + host);
        copy(player, "manage.domain.cname", target, "host", host);
    }

    private int leaseHours() {
        return CustomDomains.leaseHours(plugin.getConfig().getLong("domains.lease-hours", CustomDomains.DEFAULT_LEASE_HOURS));
    }

    private void members(Player player, Server server, Runnable back, int page) {
        int revision = plugin.network.directoryRevision();
        ui.open(player, ui.screen(player, "members", back, screen -> {
            Server current = plugin.network.server(server, revision);
            if (ServerAccess.of(current, LobbyPlayers.id(player)) != ServerAccess.OWNER) {
                screen.notice(Material.BARRIER, "error.permission");
                return;
            }
            List<String> members = current.getMemberUuidsList();
            List<String> visible = DirectoryQuery.slice(members, page, LobbyUi.GRID.size());
            if (members.isEmpty()) screen.notice(Material.PLAYER_HEAD, "manage.members.empty");
            for (int i = 0; i < visible.size(); i++) {
                String id = visible.get(i);
                String name = plugin.identity.display(id, id);
                screen.put(LobbyUi.GRID.get(i), "member", Material.PLAYER_HEAD,
                    ui.text(player, "manage.members.name", "player", name),
                    List.of(plugin.directory.role(player, ServerAccess.of(current, id))), () ->
                        member(player, current, id, name, back, page));
            }
            screen.action("add", 53, Material.LIME_DYE, "manage.members.add", () -> addMember(player, current, back));
            screen.pager(page + 1, page > 0 ? () -> members(player, server, back, page - 1) : null,
                (page + 1) * LobbyUi.GRID.size() < members.size()
                    ? () -> members(player, plugin.network.server(server, revision), back, page + 1) : null);
        }));
    }

    private void member(Player player, Server server, String member, String name, Runnable back, int page) {
        Runnable roster = () -> members(player, server, back, page);
        ui.open(player, ui.screen(player, "members", roster, screen -> {
            ServerAccess role = ServerAccess.of(server, member);
            screen.tile("member-summary", 13, Material.PLAYER_HEAD, ui.text(player, "manage.members.name", "player", name),
                List.of(plugin.directory.role(player, role)), null);
            if (server.getKind() == ServerKind.SERVER_KIND_PERSISTENT) {
                boolean promote = role == ServerAccess.MEMBER;
                screen.action("admin", 21, promote ? Material.LIME_DYE : Material.YELLOW_DYE,
                    promote ? "manage.members.promote" : "manage.members.demote", () -> {
                        var change = ServerAccess.adminChange(server, LobbyPlayers.id(player), member, promote);
                        plugin.mutate(player, () -> plugin.backend.rpc().updateServer(change).thenApply(updated -> {
                            if (updated.getAdminMemberUuidsList().contains(member) != promote) {
                                throw new NexusRpcException("unimplemented", "The admin role change was not applied");
                            }
                            return updated;
                        }), updated -> {
                            ui.say(player, "server.saved");
                            if (screen.active()) members(player, updated, back, page);
                        }, failure -> plugin.error(player, failure));
                    });
            }
            screen.action("remove", 23, Material.RED_DYE, "manage.members.remove", () ->
                removeMember(player, server, member, name, back, page));
        }));
    }

    private void addMember(Player player, Server server, Runnable back) {
        Runnable reopen = () -> members(player, server, back, 0);
        ui.textDialog(player, "manage.member", "", 16, name -> {
            LobbyUi.Screen working = ui.screen(player, "members", back, screen -> screen.notice(Material.CLOCK, "nav.working"));
            ui.open(player, working);
            plugin.receive(player, plugin.identity.lookup(name), result -> {
                if (!working.active()) return;
                if (result.isEmpty()) {
                    ui.say(player, "player.unknown", "player", name);
                    reopen.run();
                } else {
                    plugin.mutate(player, () -> plugin.backend.rpc().updateServer(request(player, server)
                        .addAddMemberUuids(result.get().getUuid()).build()), updated -> {
                            ui.say(player, "server.saved");
                            if (working.active()) members(player, updated, back, 0);
                        }, error -> {
                            plugin.error(player, error);
                            if (working.active()) reopen.run();
                        });
                }
            }, error -> {
                plugin.error(player, error);
                if (working.active()) reopen.run();
            });
        }, reopen);
    }

    private void removeMember(Player player, Server server, String member, String name, Runnable back, int page) {
        ConfirmMenu.open(ui, player, "manage.members.confirm", name, () -> members(player, server, back, page), screen ->
            plugin.mutate(player, () -> plugin.backend.rpc().updateServer(request(player, server).addRemoveMemberUuids(member).build()),
                updated -> {
                    ui.say(player, "server.saved");
                    int finalPage = Math.min(page, Math.max(0, updated.getMemberUuidsCount() - 1) / LobbyUi.GRID.size());
                    if (screen.active()) members(player, updated, back, finalPage);
                }, error -> plugin.error(player, error)));
    }

    private void delete(Player player, Server server, Runnable back, Runnable done) {
        ConfirmMenu.open(ui, player, "manage.delete.confirm", server.getDisplayName(), back, screen ->
            plugin.mutate(player, () -> plugin.backend.rpc().deleteServer(DeleteServerRequest.newBuilder()
                .setActorUuid(LobbyPlayers.id(player)).setId(server.getId()).build()), ignored -> {
                    ui.say(player, "manage.delete.done", "name", server.getDisplayName());
                    plugin.players.refreshProfile(player);
                    if (screen.active()) done.run();
                }, error -> plugin.error(player, error)));
    }

    private void edit(Player player, UpdateServerRequest.Builder request, Runnable back, boolean delegated) {
        LobbyUi.Screen processing = ui.screen(player, "manage", back, screen -> screen.notice(Material.CLOCK, "nav.working"));
        ui.open(player, processing);
        if (!plugin.mutate(player, () -> plugin.backend.rpc().updateServer(request.build()), server -> {
            ui.say(player, "server.saved");
            if (processing.active()) back.run();
        }, error -> {
            managementError(player, error, delegated);
            if (processing.active()) back.run();
        })) back.run();
    }

    private <T> void execute(Player player, LobbyUi.Screen screen, Supplier<CompletableFuture<T>> call, Runnable back,
                             boolean delegated, Server server) {
        plugin.mutate(player, call, result -> {
            ui.say(player, "server.saved");
            if (screen.active()) back.run();
        }, error -> {
            if (PlanPause.refused(error, server)) {
                plugin.paused(player, server);
                // The pause mark may be newer than this screen.
                if (screen.active()) back.run();
            } else {
                managementError(player, error, delegated);
            }
        });
    }

    private void managementError(Player player, Throwable failure, boolean delegated) {
        if (delegated && LobbyPlugin.cause(failure) instanceof NexusRpcException rpc && rpc.code().equals("permission_denied")) {
            ui.say(player, "manage.in-world");
        } else {
            plugin.error(player, failure);
        }
    }

    private void copy(Player player, String key, String value, String... context) {
        var args = java.util.Arrays.copyOf(context, context.length + 2);
        args[context.length] = "value";
        args[context.length + 1] = value;
        player.sendMessage(ui.text(player, key, args).clickEvent(ClickEvent.copyToClipboard(value))
            .hoverEvent(HoverEvent.showText(ui.text(player, "server.copy-help"))));
    }

    private static UpdateServerRequest.Builder request(Player player, Server server) {
        return UpdateServerRequest.newBuilder().setActorUuid(LobbyPlayers.id(player)).setId(server.getId());
    }
}
