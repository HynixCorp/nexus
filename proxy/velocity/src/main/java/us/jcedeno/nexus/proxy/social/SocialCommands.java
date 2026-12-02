package us.jcedeno.nexus.proxy.social;

import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.social.SocialClient;
import us.jcedeno.nexus.proto.v1.*;

/** Network social commands. All control-plane requests complete asynchronously. */
public final class SocialCommands {
    private static final Map<String, FriendAction> FRIEND = Map.of(
            "add", FriendAction.FRIEND_ACTION_REQUEST, "accept", FriendAction.FRIEND_ACTION_ACCEPT,
            "deny", FriendAction.FRIEND_ACTION_DENY, "remove", FriendAction.FRIEND_ACTION_REMOVE,
            "block", FriendAction.FRIEND_ACTION_BLOCK, "unblock", FriendAction.FRIEND_ACTION_UNBLOCK,
            "join", FriendAction.FRIEND_ACTION_JOIN);
    private static final Map<String, SocialPartyAction> PARTY = Map.of(
            "create", SocialPartyAction.SOCIAL_PARTY_ACTION_CREATE, "invite", SocialPartyAction.SOCIAL_PARTY_ACTION_INVITE,
            "accept", SocialPartyAction.SOCIAL_PARTY_ACTION_ACCEPT, "deny", SocialPartyAction.SOCIAL_PARTY_ACTION_DENY,
            "kick", SocialPartyAction.SOCIAL_PARTY_ACTION_KICK, "promote", SocialPartyAction.SOCIAL_PARTY_ACTION_PROMOTE,
            "leave", SocialPartyAction.SOCIAL_PARTY_ACTION_LEAVE, "disband", SocialPartyAction.SOCIAL_PARTY_ACTION_DISBAND,
            "warp", SocialPartyAction.SOCIAL_PARTY_ACTION_WARP, "chat", SocialPartyAction.SOCIAL_PARTY_ACTION_CHAT);
    private static final Map<String, SocialGuildAction> GUILD = Map.ofEntries(
            Map.entry("create", SocialGuildAction.SOCIAL_GUILD_ACTION_CREATE), Map.entry("invite", SocialGuildAction.SOCIAL_GUILD_ACTION_INVITE),
            Map.entry("accept", SocialGuildAction.SOCIAL_GUILD_ACTION_ACCEPT_INVITE), Map.entry("deny", SocialGuildAction.SOCIAL_GUILD_ACTION_DENY_INVITE),
            Map.entry("join", SocialGuildAction.SOCIAL_GUILD_ACTION_REQUEST_JOIN), Map.entry("approve", SocialGuildAction.SOCIAL_GUILD_ACTION_APPROVE_JOIN),
            Map.entry("decline", SocialGuildAction.SOCIAL_GUILD_ACTION_DENY_JOIN), Map.entry("kick", SocialGuildAction.SOCIAL_GUILD_ACTION_KICK),
            Map.entry("promote", SocialGuildAction.SOCIAL_GUILD_ACTION_PROMOTE), Map.entry("demote", SocialGuildAction.SOCIAL_GUILD_ACTION_DEMOTE),
            Map.entry("transfer", SocialGuildAction.SOCIAL_GUILD_ACTION_TRANSFER), Map.entry("leave", SocialGuildAction.SOCIAL_GUILD_ACTION_LEAVE),
            Map.entry("disband", SocialGuildAction.SOCIAL_GUILD_ACTION_DISBAND), Map.entry("motd", SocialGuildAction.SOCIAL_GUILD_ACTION_SET_MOTD),
            Map.entry("chat", SocialGuildAction.SOCIAL_GUILD_ACTION_CHAT));
    private static final Map<String, List<String>> ACTIONS = Map.of(
            "friend", choices(FRIEND, "list", "requests", "settings"),
            "party", choices(PARTY, "list", "queue"),
            "guild", choices(GUILD, "list", "top", "requests"),
            "ignore", List.of("list", "remove"));
    private static final Set<String> USER_ERRORS = Set.of("permission_denied", "failed_precondition", "not_found",
            "invalid_argument", "already_exists", "resource_exhausted", "unauthenticated");

    private final SocialClient api;
    private final SocialText text;
    private final Logger log;

    /** Uses the proxy's live language templates and its configured control-plane client. */
    public SocialCommands(SocialClient api, BiFunction<String, String[], Component> templates, Logger log) {
        this.api = api;
        this.text = new SocialText(templates);
        this.log = log;
    }

    /** Replaces the original proxy party commands with SocialService and installs the new commands. */
    static void register(ProxyServer proxy, Object plugin,
                         java.util.function.Function<com.velocitypowered.api.command.CommandSource, SocialCommands> localized) {
        var manager = proxy.getCommandManager();
        manager.unregister("party");
        for (String name : List.of("friend", "party", "guild", "msg", "r", "ignore")) {
            var meta = manager.metaBuilder(name).plugin(plugin).build();
            manager.register(meta, new SimpleCommand() {
                @Override public void execute(Invocation invocation) {
                    var commands = localized.apply(invocation.source());
                    if (!(invocation.source() instanceof Player player)) {
                        invocation.source().sendMessage(commands.text.render("players-only"));
                        return;
                    }
                    if (!player.isActive()) return;
                    commands.run(name, player.getUniqueId().toString(), invocation.arguments(),
                            message -> { if (player.isActive()) player.sendMessage(message); });
                }

                @Override public List<String> suggest(Invocation invocation) {
                    var actions = suggestions(name, invocation.arguments());
                    if (actions != null) return actions;
                    var args = invocation.arguments();
                    return filter(proxy.getAllPlayers().stream().map(Player::getUsername).toList(), prefix(args));
                }
            });
        }
    }

    CompletableFuture<Void> run(String command, String actor, String[] args, Consumer<Component> player) {
        try {
            var task = switch (command) {
                case "friend" -> friend(actor, args, player);
                case "party" -> party(actor, args, player);
                case "guild" -> guild(actor, args, player);
                case "msg", "r" -> message(command, actor, args, player);
                case "ignore" -> ignore(actor, args, player);
                default -> throw new IllegalArgumentException();
            };
            return task.exceptionally(failure -> {
                Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                        ? failure.getCause() : failure;
                if (cause instanceof NexusRpcException rpc && USER_ERRORS.contains(rpc.code())) {
                    player.accept(text.render("rpc-error", "detail", rpc.getMessage()));
                } else {
                    log.warn("Social command /{} failed", command, cause);
                    player.accept(text.render("error"));
                }
                return null;
            });
        } catch (IllegalArgumentException invalid) {
            player.accept(text.render("social-usage-" + command));
            return CompletableFuture.completedFuture(null);
        }
    }

    private CompletableFuture<Void> friend(String actor, String[] args, Consumer<Component> player) {
        String action = action(args);
        return switch (action) {
            case "list", "requests" -> {
                require(args.length <= 1);
                yield api.getFriends(GetFriendsRequest.newBuilder().setActorUuid(actor).build()).thenAccept(reply -> {
                    if (action.equals("requests")) {
                        reply.getIncomingList().forEach(sender -> player.accept(text.friendRequest(sender)));
                        reply.getOutgoingList().forEach(target -> player.accept(text.render("social-friend-pending",
                                "name", SocialText.name(target))));
                        if (reply.getIncomingCount() + reply.getOutgoingCount() == 0) player.accept(text.render("social-empty"));
                        return;
                    }
                    reply.getFriendsList().forEach(friend -> player.accept(text.render(
                            friend.getOnline() ? "social-friend-online" : "social-friend-offline",
                            "name", SocialText.name(friend.getPlayer()),
                            "location", friend.getGameType().isBlank() ? friend.getServerId() : friend.getGameType())));
                    if (reply.getFriendsCount() == 0) player.accept(text.render("social-empty"));
                });
            }
            case "settings" -> settings(actor, args, player);
            default -> {
                require(args.length == 2 && FRIEND.containsKey(action));
                yield changeFriend(actor, FRIEND.get(action), args[1], player);
            }
        };
    }

    private CompletableFuture<Void> settings(String actor, String[] args, Consumer<Component> player) {
        if (args.length == 1) {
            return api.getFriends(GetFriendsRequest.newBuilder().setActorUuid(actor).build())
                    .thenAccept(response -> player.accept(text.settings(response.getSettings())));
        }
        require(args.length == 3);
        var change = SocialSettings.newBuilder();
        String value = args[2].toLowerCase(Locale.ROOT);
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "requests" -> {
                require(!value.equals("friends"));
                change.setFriendRequests(privacy(value));
            }
            case "messages" -> change.setPrivateMessages(privacy(value));
            case "notifications" -> {
                require(value.equals("on") || value.equals("off"));
                change.setFriendNotifications(value.equals("on"));
            }
            default -> throw new IllegalArgumentException();
        }
        return api.updateSettings(UpdateSocialSettingsRequest.newBuilder().setActorUuid(actor)
                .setSettings(change).build()).thenAccept(reply -> player.accept(text.settings(reply.getSettings())));
    }

    private CompletableFuture<Void> changeFriend(String actor, FriendAction action, String target, Consumer<Component> player) {
        return api.changeFriend(ChangeFriendRequest.newBuilder().setActorUuid(actor).setAction(action).setTarget(target).build())
                .thenAccept(reply -> player.accept(text.render(action == FriendAction.FRIEND_ACTION_JOIN
                        ? "social-transfer-requested" : "social-saved")));
    }

    private CompletableFuture<Void> ignore(String actor, String[] args, Consumer<Component> player) {
        if (args.length == 0 || action(args).equals("list")) {
            require(args.length <= 1);
            return api.getFriends(GetFriendsRequest.newBuilder().setActorUuid(actor).build()).thenAccept(reply -> {
                var names = reply.getBlockedList().stream().map(SocialText::name).toList();
                player.accept(text.render(names.isEmpty() ? "social-empty" : "social-blocked", "names", String.join(", ", names)));
            });
        }
        if (action(args).equals("remove")) {
            require(args.length == 2);
            return changeFriend(actor, FriendAction.FRIEND_ACTION_UNBLOCK, args[1], player);
        }
        require(args.length == 1);
        return changeFriend(actor, FriendAction.FRIEND_ACTION_BLOCK, args[0], player);
    }

    private CompletableFuture<Void> message(String command, String actor, String[] args, Consumer<Component> player) {
        boolean direct = command.equals("msg");
        require(args.length >= (direct ? 2 : 1));
        String message = join(args, direct ? 1 : 0);
        return api.sendMessage(SendSocialMessageRequest.newBuilder().setActorUuid(actor)
                .setTarget(direct ? args[0] : "").setText(message).build())
                .thenAccept(reply -> player.accept(text.dm("social-dm-to", reply.getRecipient(), message, reply.getEvidenceRef())));
    }

    private CompletableFuture<Void> party(String actor, String[] args, Consumer<Component> player) {
        String action = action(args);
        if (action.equals("list")) {
            require(args.length <= 1);
            return api.getParty(GetSocialPartyRequest.newBuilder().setActorUuid(actor).build()).thenAccept(reply -> {
                var party = reply.getParty();
                if (reply.hasParty()) {
                    player.accept(text.render("social-party-list", "leader", SocialText.name(party.getLeader()),
                            "members", String.join(", ", party.getMembersList().stream().map(SocialText::name).toList()),
                            "limit", Integer.toString(party.getSizeLimit())));
                } else if (reply.getInvitationsCount() == 0) player.accept(text.render("social-empty"));
                reply.getInvitationsList().forEach(invite -> player.accept(text.partyInvite(invite.getSender(), invite.getGroupId())));
            });
        }
        if (action.equals("queue")) {
            require(args.length == 3 || args.length == 4);
            return api.enqueueParty(EnqueueSocialPartyRequest.newBuilder().setActorUuid(actor).setGameType(args[1])
                    .setMode(args[2]).setRegion(args.length == 4 ? args[3] : "").build())
                    .thenAccept(reply -> player.accept(text.render("social-queue", "position", Integer.toString(reply.getTicket().getPosition()))));
        }
        require(PARTY.containsKey(action));
        var request = ChangeSocialPartyRequest.newBuilder().setActorUuid(actor).setAction(PARTY.get(action));
        switch (action) {
            case "invite", "accept", "deny", "kick", "promote" -> {
                require(args.length == 2);
                request.setTarget(args[1]);
            }
            case "chat" -> {
                require(args.length >= 2);
                request.setText(join(args, 1));
            }
            default -> require(args.length == 1);
        }
        return api.changeParty(request.build()).thenAccept(reply -> {
            if (!action.equals("chat")) player.accept(text.render("social-saved"));
        });
    }

    private CompletableFuture<Void> guild(String actor, String[] args, Consumer<Component> player) {
        String action = action(args);
        if (action.equals("top")) {
            require(args.length == 1);
            return api.getGuildLeaderboard(GetGuildLeaderboardRequest.newBuilder().setActorUuid(actor).setLimit(10).build())
                    .thenAccept(reply -> {
                        if (reply.getEntriesCount() == 0) player.accept(text.render("social-empty"));
                        reply.getEntriesList().forEach(entry -> player.accept(text.render("social-guild-rank",
                                "rank", Integer.toString(entry.getRank()), "name", entry.getName(), "tag", entry.getTag(),
                                "xp", Long.toString(entry.getXp()), "level", Long.toString(entry.getLevel()))));
                    });
        }
        if (action.equals("list") || action.equals("requests")) {
            require(args.length <= 1);
            return api.getGuild(GetSocialGuildRequest.newBuilder().setActorUuid(actor).build()).thenAccept(reply -> {
                if (action.equals("requests")) {
                    reply.getJoinRequestsList().forEach(request -> player.accept(text.guildRequest(request, reply.getGuild().getName())));
                    if (reply.getJoinRequestsCount() == 0) player.accept(text.render("social-empty"));
                    return;
                }
                if (reply.hasGuild()) {
                    var guild = reply.getGuild();
                    player.accept(text.render("social-guild-list", "name", guild.getName(), "tag", guild.getTag(),
                            "level", Long.toString(guild.getLevel()), "xp", Long.toString(guild.getXp()), "motd", guild.getMotd()));
                    guild.getMembersList().forEach(member -> player.accept(text.render("social-guild-member",
                            "name", SocialText.name(member.getPlayer()), "role", SocialText.role(member.getRole()))));
                } else if (reply.getInvitationsCount() == 0) player.accept(text.render("social-empty"));
                reply.getInvitationsList().forEach(invite -> player.accept(text.guildInvite(invite.getSender(), invite.getGroupId(), "")));
            });
        }
        require(GUILD.containsKey(action));
        var request = ChangeSocialGuildRequest.newBuilder().setActorUuid(actor).setAction(GUILD.get(action));
        switch (action) {
            case "create" -> {
                require(args.length >= 3);
                request.setTag(args[1]).setName(join(args, 2));
            }
            case "chat", "join", "motd" -> {
                require(args.length >= 2 || action.equals("motd"));
                if (action.equals("join")) request.setTarget(join(args, 1));
                else request.setText(join(args, 1));
            }
            case "invite", "accept", "deny", "approve", "decline", "kick", "promote", "demote", "transfer" -> {
                require(args.length == 2);
                request.setTarget(args[1]);
            }
            default -> require(args.length == 1);
        }
        return api.changeGuild(request.build()).thenAccept(reply -> {
            if (!action.equals("chat")) player.accept(text.render("social-saved"));
        });
    }

    static List<String> suggestions(String command, String[] args) {
        String action = action(args);
        if (command.equals("msg")) return args.length <= 1 ? null : List.of();
        if (command.equals("ignore")) {
            if (args.length <= 1 || args.length == 2 && action.equals("remove")) return null;
            return List.of();
        }
        if (args.length <= 1) return filter(ACTIONS.getOrDefault(command, List.of()), prefix(args));
        if (command.equals("friend") && action.equals("settings")) {
            if (args.length == 2) return filter(List.of("requests", "messages", "notifications"), prefix(args));
            if (args.length == 3) {
                List<String> choices = switch (args[1].toLowerCase(Locale.ROOT)) {
                    case "requests" -> List.of("everyone", "nobody");
                    case "messages" -> List.of("everyone", "friends", "nobody");
                    case "notifications" -> List.of("on", "off");
                    default -> List.of();
                };
                return filter(choices, prefix(args));
            }
        }
        if (args.length == 2 && (command.equals("friend") && FRIEND.containsKey(action)
                || command.equals("party") && Set.of("invite", "accept", "deny", "kick", "promote").contains(action)
                || command.equals("guild") && Set.of("invite", "approve", "decline", "kick", "promote", "demote", "transfer").contains(action))) {
            return null;
        }
        return List.of();
    }

    private static List<String> choices(Map<String, ?> actions, String... extra) {
        return java.util.stream.Stream.concat(actions.keySet().stream(), Arrays.stream(extra)).sorted().toList();
    }

    static List<String> filter(List<String> suggestions, String prefix) {
        return suggestions.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT)))
                .distinct().sorted(Comparator.naturalOrder()).limit(40).toList();
    }

    private static String action(String[] args) {
        return args.length == 0 ? "list" : args[0].toLowerCase(Locale.ROOT);
    }

    private static String prefix(String[] args) { return args.length == 0 ? "" : args[args.length - 1]; }

    private static String join(String[] args, int from) {
        return String.join(" ", Arrays.copyOfRange(args, from, args.length));
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }

    private static SocialPrivacy privacy(String value) {
        return switch (value) {
            case "everyone" -> SocialPrivacy.SOCIAL_PRIVACY_EVERYONE;
            case "friends" -> SocialPrivacy.SOCIAL_PRIVACY_FRIENDS;
            case "nobody" -> SocialPrivacy.SOCIAL_PRIVACY_NOBODY;
            default -> throw new IllegalArgumentException();
        };
    }
}
