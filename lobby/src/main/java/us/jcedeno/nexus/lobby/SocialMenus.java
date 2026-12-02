package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.FriendAction.*;
import static us.jcedeno.nexus.proto.v1.SocialPartyAction.*;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.social.SocialClient;
import us.jcedeno.nexus.proto.v1.*;

/** Social service menus and opt-in guild chat for the current lobby session. */
final class SocialMenus implements Listener {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;
    private final SocialClient rpc;
    private final Set<UUID> guildChat = ConcurrentHashMap.newKeySet();
    private final AsyncCache<String, GetFriendsResponse> friends = new AsyncCache<>(Duration.ofSeconds(8));
    private final AsyncCache<String, java.util.Optional<GetSocialPartyResponse>> parties = new AsyncCache<>(Duration.ofSeconds(8));
    private final AsyncCache<String, GetSocialGuildResponse> guilds = new AsyncCache<>(Duration.ofSeconds(10));

    SocialMenus(LobbyPlugin plugin, SocialClient rpc) {
        this.plugin = plugin;
        this.ui = plugin.ui;
        this.rpc = rpc;
    }

    CompletableFuture<EnqueueResponse> enqueue(String player, String game, String mode, String region) {
        var request = EnqueueSocialPartyRequest.newBuilder().setActorUuid(player).setGameType(game).setMode(mode).setRegion(region).build();
        return rpc.enqueueParty(request)
            .thenApply(EnqueueSocialPartyResponse::getTicket);
    }

    void quit(Player player) {
        String id = LobbyPlayers.id(player);
        friends.invalidate(id);
        parties.invalidate(id);
        guilds.invalidate(id);
        guildChat.remove(player.getUniqueId());
    }

    void home(Player player) {
        ui.open(player, ui.screen(player, "social", null, screen -> {
            screen.action("friends", 21, Material.PLAYER_HEAD, "social.friends", () -> friends(player, false, 0));
            screen.action("party", 22, Material.CAKE, "social.party", () -> party(player, 0));
            screen.action("guild", 23, Material.WHITE_BANNER, "social.guild", () -> guild(player, 0));
        }));
    }

    private void friends(Player player, boolean requests, int page) {
        String id = LobbyPlayers.id(player);
        ui.load(player, "friends", () -> home(player), () -> friends.get(id, () -> rpc == null
            ? CompletableFuture.completedFuture(GetFriendsResponse.getDefaultInstance()) :
            rpc.getFriends(GetFriendsRequest.newBuilder().setActorUuid(id).build())), (screen, response) -> {
                screen.action("requests", 4, Material.PAPER, requests ? "social.friends" : "social.requests",
                    () -> friends(player, !requests, 0));
                screen.action("add", 53, Material.LIME_DYE, "social.add-friend", () -> ui.textDialog(player,
                    "social.target", "", 16, target -> changeFriend(player, FRIEND_ACTION_REQUEST, target.strip(),
                        () -> friends(player, requests, 0)), () -> friends(player, requests, page)));
                if (requests) {
                    var incoming = response.getIncomingList();
                    drawPage(screen, incoming, page, below -> friends(player, true, below), "social.no-requests", (slot, ref) ->
                        screen.put(slot, "request", Material.PAPER, ui.text(player, "social.person", "name", name(ref)),
                            List.of(ui.text(player, "social.accept-help")), () -> ui.dialog(player,
                                ui.text(player, "social.accept-friend", "name", name(ref)), List.of(), List.of(),
                                ignored -> changeFriend(player, FRIEND_ACTION_ACCEPT, ref.getUuid(), () -> friends(player, true, page)),
                                () -> friends(player, true, page))));
                } else {
                    drawPage(screen, response.getFriendsList(), page, below -> friends(player, false, below), "social.no-friends",
                        (slot, friend) -> {
                            var lore = new java.util.ArrayList<net.kyori.adventure.text.Component>();
                            lore.add(ui.text(player, friend.getOnline() ? "social.online" : "social.offline"));
                            if (friend.getJoinable()) lore.add(ui.text(player, "social.join-friend",
                                "game", ui.gameName(friend.getGameType())));
                            screen.put(slot, "friend", Material.PLAYER_HEAD,
                                ui.text(player, "social.person", "name", name(friend.getPlayer())), lore,
                                friend.getJoinable() ? () -> {
                                    var session = plugin.players.session(player);
                                    if (session != null && session.queue.phase() != QueueState.Phase.IDLE) {
                                        ui.say(player, "transfer.queue-first");
                                        return;
                                    }
                                    plugin.transfers.cancel(player, false);
                                    changeFriend(player, FRIEND_ACTION_JOIN, friend.getPlayer().getUuid(), null);
                                } : null);
                        });
                }
            });
    }

    private void changeFriend(Player player, FriendAction action, String target, Runnable redraw) {
        var request = ChangeFriendRequest.newBuilder().setActorUuid(LobbyPlayers.id(player)).setAction(action).setTarget(target).build();
        edit(player, () -> rpc.changeFriend(request), () -> {
            friends.invalidate(request.getActorUuid());
            if (redraw != null) redraw.run();
        }, null);
    }

    void party(Player player, int page) {
        if (rpc == null) {
            plugin.playerMenus.party(player, page);
            return;
        }
        String id = LobbyPlayers.id(player);
        ui.load(player, "party", () -> home(player), () -> parties.get(id, () -> rpc.getParty(
            GetSocialPartyRequest.newBuilder().setActorUuid(id).build()).thenApply(java.util.Optional::of)
                .exceptionallyCompose(error -> unimplemented(error) ? CompletableFuture.completedFuture(java.util.Optional.empty())
                    : CompletableFuture.failedFuture(error))), (screen, result) -> {
                if (result.isEmpty()) {
                    plugin.main(() -> { if (screen.active()) plugin.playerMenus.party(player, page); });
                    return;
                }
                var response = result.get();
                var party = response.getParty();
                boolean leader = id.equals(party.getLeader().getUuid());
                if (!response.hasParty() || leader) screen.action("invite", 46, Material.LIME_DYE, "party.invite",
                    () -> ui.textDialog(player, "party.target", "", 16, target ->
                        partyEdit(player, SOCIAL_PARTY_ACTION_INVITE, target.strip()), () -> party(player, page)));
                if (!response.hasParty()) {
                    if (!response.getInvitationsList().isEmpty()) drawPage(screen, response.getInvitationsList(), page,
                        next -> party(player, next), "party.empty", (slot, invite) ->
                            screen.put(slot, "invite", Material.PAPER, ui.text(player, "social.party-invite",
                                "name", name(invite.getSender())), List.of(ui.text(player, "social.accept-help")),
                                () -> accept(player, invite.getGroupId())));
                    else screen.notice(Material.PLAYER_HEAD, "party.empty");
                    return;
                }
                screen.tile("size", 4, Material.PAPER, ui.text(player, "social.party-size",
                    "size", Integer.toString(party.getMembersCount()), "limit", Integer.toString(party.getSizeLimit())), List.of(), null);
                drawPage(screen, party.getMembersList(), page, next -> party(player, next), "party.empty", (slot, member) ->
                    screen.put(slot, "member", Material.PLAYER_HEAD, ui.text(player, member.getUuid().equals(party.getLeader().getUuid())
                        ? "party.leader" : "party.member", "name", name(member)), List.of(), null));
                if (leader) {
                    screen.action("warp", 51, Material.ENDER_PEARL, "social.warp", () -> partyEdit(player, SOCIAL_PARTY_ACTION_WARP, ""));
                    screen.action("queue", 52, Material.COMPASS, "social.queue", () -> plugin.games.home(player));
                }
                screen.action("leave", 53, Material.RED_DYE, "party.leave", () -> partyEdit(player, SOCIAL_PARTY_ACTION_LEAVE, ""));
            });
    }

    void accept(Player player, String invite) {
        if (rpc == null) {
            plugin.playerMenus.accept(player, invite);
            return;
        }
        partyEdit(player, SOCIAL_PARTY_ACTION_ACCEPT, invite);
    }

    private void partyEdit(Player player, SocialPartyAction action, String target) {
        String id = LobbyPlayers.id(player);
        var request = ChangeSocialPartyRequest.newBuilder().setActorUuid(id).setAction(action).setTarget(target).build();
        edit(player, () -> rpc.changeParty(request),
            () -> {
                parties.invalidate(id);
                party(player, 0);
            }, () -> {
                if (action == SOCIAL_PARTY_ACTION_ACCEPT) plugin.playerMenus.accept(player, target);
                else plugin.playerMenus.party(player, 0);
            });
    }

    private void guild(Player player, int page) {
        String id = LobbyPlayers.id(player);
        ui.load(player, "guild", () -> home(player), () -> guilds.get(id, () -> rpc == null
            ? CompletableFuture.completedFuture(GetSocialGuildResponse.getDefaultInstance())
            : rpc.getGuild(GetSocialGuildRequest.newBuilder().setActorUuid(id).build())), (screen, response) -> {
                if (!response.hasGuild()) {
                    guildChat.remove(player.getUniqueId());
                    screen.notice(Material.WHITE_BANNER, "social.no-guild");
                    return;
                }
                SocialGuild guild = response.getGuild();
                screen.tile("guild", 4, Material.WHITE_BANNER, ui.text(player, "social.guild-info",
                    "guild", guild.getName(), "tag", guild.getTag()), List.of(ui.text(player, "social.guild-level",
                        "level", Long.toString(guild.getLevel()), "xp", Long.toString(guild.getXp())),
                    ui.text(player, "store.detail", "value", guild.getMotd())), null);
                drawPage(screen, guild.getMembersList(), page, next -> guild(player, next), "social.no-guild", (slot, member) ->
                    screen.put(slot, "member", Material.PLAYER_HEAD, ui.text(player, "social.person", "name", name(member.getPlayer())),
                        List.of(ui.text(player, "social.guild-role", "role", LobbyUi.label(member.getRole().name()
                            .replace("GUILD_ROLE_", "").toLowerCase(java.util.Locale.ROOT)))), null));
                boolean enabled = guildChat.contains(player.getUniqueId());
                screen.action("chat", 53, enabled ? Material.LIME_DYE : Material.GRAY_DYE,
                    enabled ? "social.chat-on" : "social.chat-off", () -> {
                        if (!guildChat.add(player.getUniqueId())) {
                            guildChat.remove(player.getUniqueId());
                            ui.say(player, "social.chat-off");
                        } else ui.say(player, "social.chat-on");
                        screen.refresh();
                    });
            });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (!guildChat.contains(player.getUniqueId())) return;
        event.setCancelled(true);
        String message = PlainTextComponentSerializer.plainText().serialize(event.message());
        plugin.main(() -> {
            if (!player.isOnline() || !guildChat.contains(player.getUniqueId())) return;
            var request = ChangeSocialGuildRequest.newBuilder().setActorUuid(LobbyPlayers.id(player))
                .setAction(SocialGuildAction.SOCIAL_GUILD_ACTION_CHAT).setText(message).build();
            plugin.receive(player, rpc.changeGuild(request),
                ignored -> {}, error -> plugin.error(player, error));
        });
    }

    private <T> void drawPage(LobbyUi.Screen screen, List<T> values, int page, IntConsumer changePage, String empty,
                              java.util.function.BiConsumer<Integer, T> tile) {
        var rows = DirectoryQuery.slice(values, page, LobbyUi.GRID.size());
        for (int i = 0; i < rows.size(); i++) tile.accept(LobbyUi.GRID.get(i), rows.get(i));
        if (rows.isEmpty()) screen.notice(Material.PAPER, empty);
        screen.pager(page + 1, page > 0 ? () -> changePage.accept(page - 1) : null,
            (page + 1) * LobbyUi.GRID.size() < values.size() ? () -> changePage.accept(page + 1) : null);
    }

    private <T> void edit(Player player, Supplier<CompletableFuture<T>> action, Runnable redraw, Runnable legacy) {
        if (rpc == null) {
            ui.say(player, "error.unimplemented");
            return;
        }
        plugin.mutate(player, action, ignored -> {
            ui.say(player, "social.updated");
            redraw.run();
        }, error -> {
            if (legacy != null && unimplemented(error)) legacy.run();
            else plugin.error(player, error);
        });
    }

    static boolean unimplemented(Throwable error) {
        return LobbyPlugin.cause(error) instanceof NexusRpcException rpc && rpc.code().equals("unimplemented");
    }

    private String name(PlayerRef ref) {
        return ref.getName().isBlank() ? plugin.identity.display(ref.getUuid(), "?") : ref.getName();
    }
}
