package us.jcedeno.nexus.proxy;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.net.URI;
import java.util.*;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.*;
import static us.jcedeno.nexus.client.NexusEvents.*;

/** Proxy commands. Blocking KV reads and RPC waits run on short-lived virtual threads. */
final class ProxyCommands {
    private final NexusProxyPlugin plugin;

    ProxyCommands(NexusProxyPlugin plugin) { this.plugin = plugin; }

    void register() {
        register("hub", "", "lobby");
        String sourceUrl = sourceUrl(System.getenv("NEXUS_SOURCE_URL"));
        var manager = plugin.proxy.getCommandManager();
        var meta = manager.metaBuilder("source").plugin(plugin).build();
        manager.register(meta, (SimpleCommand) invocation -> {
            var source = invocation.source();
            source.sendMessage(sourceMessage(plugin.messages.forSource(source), sourceUrl));
        });
        for (String cmd : List.of("play", "leavequeue", "join", "party")) register(cmd, "");
        for (String cmd : List.of("find", "send", "alert")) register(cmd, "nexus.proxy." + cmd);
        register("nexusproxy", "nexus.proxy.admin");
    }

    static Component sourceMessage(Messages messages, String url) {
        return messages.get("source", "url", url).clickEvent(ClickEvent.openUrl(url));
    }

    static String sourceUrl(String configured) {
        if (configured != null) {
            try {
                var uri = URI.create(configured.strip());
                if (uri.getHost() != null && uri.getUserInfo() == null
                        && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                    return uri.toASCIIString();
                }
            } catch (IllegalArgumentException invalid) {
                // Keep the offer available if a deployment supplies a malformed URL.
            }
        }
        return "https://github.com/HynixCorp/nexus";
    }

    private void register(String command, String permission, String... aliases) {
        var manager = plugin.proxy.getCommandManager();
        var meta = manager.metaBuilder(command).aliases(aliases).plugin(plugin).build();
        manager.register(meta, new SimpleCommand() {
            @Override public boolean hasPermission(Invocation invocation) {
                return permission.isEmpty() || invocation.source().hasPermission(permission);
            }
            @Override public void execute(Invocation invocation) {
                if (!hasPermission(invocation)) return;
                Thread.startVirtualThread(() -> {
                    var source = invocation.source();
                    try {
                        executeCommand(command, source, invocation.arguments());
                    } catch (Exception failure) {
                        Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
                        if (cause instanceof NexusRpcException rpc && Set.of("permission_denied", "failed_precondition",
                                "not_found", "invalid_argument", "already_exists", "resource_exhausted").contains(rpc.code())) {
                            source.sendMessage(plugin.messages.forSource(source).get("rpc-error", "detail", rpc.getMessage()));
                        } else {
                            plugin.log.warn("Proxy command /{} failed", command, cause);
                            source.sendMessage(plugin.messages.forSource(source).get("error"));
                        }
                    }
                });
            }
        });
    }

    private void executeCommand(String command, CommandSource source, String[] args) throws Exception {
        switch (command) {
            case "nexusproxy" -> {
                if (args.length != 1) { usage(source, "/nexusproxy status|reload"); return; }
                if (args[0].equalsIgnoreCase("reload")) {
                    say(source, plugin.reload() ? "reloaded" : "restart-required");
                } else if (args[0].equalsIgnoreCase("status")) {
                    say(source, "status", "proxy", plugin.settings.id(), "players", Integer.toString(plugin.proxy.getPlayerCount()),
                            "servers", Integer.toString(plugin.registry.size()));
                } else usage(source, "/nexusproxy status|reload");
            }
            case "alert" -> {
                if (args.length == 0) { usage(source, "/alert <message>"); return; }
                plugin.events.publish(SUBJECT_BROADCAST, BroadcastEvent.newBuilder().setMinimessage(String.join(" ", args)).build());
                say(source, "alerted");
            }
            case "find", "send" -> staff(command, source, args);
            default -> {
                if (!(source instanceof Player p)) { say(source, "players-only"); return; }
                if (!p.isActive()) return;
                boolean routesPlayer = command.equals("play") || command.equals("join") || command.equals("hub")
                        || (command.equals("party") && args.length > 0 && args[0].equalsIgnoreCase("warp"));
                if (routesPlayer && !plugin.routingReady()) { say(p, "unavailable"); return; }
                switch (command) {
                    case "hub" -> plugin.hub(p);
                    case "join" -> {
                        if (args.length != 1) { usage(p, "/join <slug-or-host>"); return; }
                        String input = args[0];
                        String expanded = input.contains(".") ? input : input + "." + plugin.settings.domains().getFirst();
                        var host = HostRouting.dedicated(expanded, plugin.settings.defaultHosts());
                        if (host.isEmpty()) { usage(p, "/join <slug-or-host>"); return; }
                        plugin.join(p, host.get(), null).join();
                    }
                    case "play" -> enqueue(p, args);
                    case "leavequeue" -> {
                        plugin.api.dequeue(p.getUniqueId().toString()).join();
                        say(p, "dequeued");
                    }
                    case "party" -> party(p, args);
                    default -> throw new IllegalArgumentException(command);
                }
            }
        }
    }

    private Optional<PlayerLocation> locate(String input) {
        var local = plugin.proxy.getPlayer(input).or(() -> plugin.local(input));
        if (local.isPresent()) return Optional.of(PlayerLocations.current(local.get(), plugin.settings.id()));
        try {
            return plugin.events.playerLocation(UUID.fromString(input).toString());
        } catch (IllegalArgumentException name) {
            return plugin.events.allServerStatuses().join().stream().flatMap(h -> h.getHeartbeat().getPlayersList().stream())
                    .filter(p -> p.getName().equalsIgnoreCase(input)).map(PlayerRef::getUuid).distinct()
                    .map(plugin.events::playerLocation).flatMap(Optional::stream).findFirst();
        }
    }

    private void staff(String command, CommandSource source, String[] args) {
        boolean send = command.equals("send");
        if (send && !plugin.routingReady()) { say(source, "unavailable"); return; }
        if (args.length != (send ? 2 : 1)) { usage(source, send ? "/send <player> <server-id>" : "/find <player>"); return; }
        var location = locate(args[0]);
        if (location.isEmpty()) { say(source, "not-found", "target", args[0]); return; }
        var where = location.get();
        if (send) {
            Server target = plugin.api.getServer(args[1]).join();
            if (target.getPhase() != ServerPhase.SERVER_PHASE_READY || !ServerRegistry.valid(target.getAddress())) {
                say(source, "unavailable");
                return;
            }
            plugin.events.publish(SUBJECT_PLAYER_ASSIGN, PlayerAssignmentEvent.newBuilder()
                    .addPlayers(where.getPlayer()).setServerId(target.getId()).setAddress(target.getAddress()).build());
            say(source, "sent", "name", where.getPlayer().getName(), "server", target.getId());
        } else say(source, "found", "name", where.getPlayer().getName(), "server", where.getServerId(), "proxy", where.getProxyId());
    }

    private Party getParty(Player p) {
        try {
            return plugin.api.getParty(p.getUniqueId().toString()).join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof NexusRpcException rpc && rpc.code().equals("not_found")) {
                return Party.getDefaultInstance();
            }
            throw failure;
        }
    }

    private static List<PlayerRef> roster(Party party) {
        Map<String, PlayerRef> refs = new LinkedHashMap<>();
        refs.put(party.getLeader().getUuid(), party.getLeader());
        party.getMembersList().forEach(ref -> refs.putIfAbsent(ref.getUuid(), ref));
        return List.copyOf(refs.values());
    }

    private void enqueue(Player p, String[] args) {
        if (args.length < 1 || args.length > 2) { usage(p, "/play <game> [mode]"); return; }
        var party = getParty(p);
        List<PlayerRef> refs = List.of(PlayerLocations.ref(p));
        if (!party.getId().isBlank()) {
            if (!leader(p, party)) return;
            refs = roster(party);
        }
        var queued = plugin.api.enqueue(EnqueueRequest.newBuilder().addAllPlayers(refs)
                .setGameType(args[0].toLowerCase(Locale.ROOT)).setMode(args.length > 1 ? args[1].toLowerCase(Locale.ROOT) : "").build()).join();
        say(p, "queued", "game", args[0], "position", Integer.toString(queued.getPosition()));
    }

    private boolean leader(Player p, Party party) {
        if (p.getUniqueId().toString().equals(party.getLeader().getUuid())) return true;
        say(p, "party-leader");
        return false;
    }

    private void party(Player p, String[] args) {
        String action = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "list";
        String uuid = p.getUniqueId().toString();
        switch (action) {
            case "invite" -> {
                if (args.length != 2) { usage(p, "/party invite <player>"); return; }
                var target = locate(args[1]);
                if (target.isEmpty()) { say(p, "not-found", "target", args[1]); return; }
                var invitee = target.get().getPlayer();
                plugin.api.inviteToParty(InviteToPartyRequest.newBuilder().setLeaderUuid(uuid).setInvitee(invitee).build()).join();
                say(p, "party-invited", "name", invitee.getName());
            }
            case "accept" -> {
                if (args.length != 2) { usage(p, "/party accept <party-id>"); return; }
                var party = plugin.api.acceptPartyInvite(AcceptPartyInviteRequest.newBuilder().setPlayerUuid(uuid)
                        .setPartyId(args[1]).build()).join();
                say(p, "party-accepted", "id", party.getId());
            }
            case "leave" -> {
                plugin.api.leaveParty(uuid).join();
                say(p, "party-left");
            }
            case "list", "warp" -> {
                var party = getParty(p);
                if (party.getId().isEmpty()) { say(p, "party-none"); return; }
                var members = roster(party);
                if (action.equals("list")) {
                    say(p, "party-list", "id", party.getId(), "members", members.stream().map(PlayerRef::getName)
                            .collect(Collectors.joining(", ")));
                    return;
                }
                if (!leader(p, party)) return;
                String server = NexusProxyPlugin.currentId(p);
                if (server.isEmpty()) { say(p, "unavailable"); return; }
                plugin.events.publish(SUBJECT_PARTY_PREFIX + party.getId(), PartyEvent.newBuilder().setType("warp")
                        .setPartyId(party.getId()).setActor(PlayerLocations.ref(p)).setTargetServerId(server)
                        .addAllMemberUuids(members.stream().map(PlayerRef::getUuid).toList()).build());
                say(p, "party-warped");
            }
            default -> usage(p, "/party invite|accept|leave|list|warp");
        }
    }

    private void usage(CommandSource source, String usage) { say(source, "usage", "usage", usage); }
    private void say(CommandSource source, String key, String... values) { source.sendMessage(plugin.messages.forSource(source).get(key, values)); }
}
