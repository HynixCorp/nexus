package us.jcedeno.nexus.proxy.social;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import com.velocitypowered.api.command.CommandSource;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.social.SocialClient;
import us.jcedeno.nexus.proto.v1.SocialEvent;
import us.jcedeno.nexus.proxy.bedrock.BedrockInvites;

/** Receives cross-proxy social events and hands transfers to normal proxy routing. */
public final class ProxySocial implements AutoCloseable {
    private static final Duration MAX_EVENT_AGE = Duration.ofMinutes(1);

    private final SocialClient client;
    private final Function<CommandSource, BiFunction<String, String[], Component>> templates;
    private final NexusEvents.Subscription subscription;
    private final ProxyServer proxy;
    private final BiConsumer<List<String>, String> transfer;
    private final Cache<String, Boolean> events = Caffeine.newBuilder()
            .maximumSize(8192).expireAfterWrite(MAX_EVENT_AGE).build();

    /** Subscribes to social events and registers the social commands. */
    public ProxySocial(ProxyServer proxy, Object plugin, SocialClient client, NexusEvents broker,
                       Function<CommandSource, BiFunction<String, String[], Component>> templates, BiConsumer<List<String>, String> transfer, Logger log) {
        this.proxy = proxy;
        this.client = client;
        this.transfer = transfer;
        this.templates = templates;
        subscription = broker.subscribe(SocialClient.EVENT_SUBJECT, SocialEvent.parser(), this::onEvent);
        SocialCommands.register(proxy, plugin, source -> new SocialCommands(client, templates.apply(source), log));
    }

    private void onEvent(SocialEvent event) {
        var created = event.getCreatedAt();
        if (event.getId().isBlank() || !event.hasCreatedAt()
                || created.getSeconds() < Instant.now().minus(MAX_EVENT_AGE).getEpochSecond()
                || events.asMap().putIfAbsent(event.getId(), Boolean.TRUE) != null) return;
        var kind = event.getKind();
        switch (kind) {
            case SOCIAL_EVENT_KIND_PARTY_WARP, SOCIAL_EVENT_KIND_JOIN_FRIEND -> {
                if (!event.getServerId().isBlank()) transfer.accept(event.getRecipientUuidsList(), event.getServerId());
            }
            default -> event.getRecipientUuidsList().stream().distinct().forEach(id -> deliver(id, event));
        }
    }

    private void deliver(String id, SocialEvent event) {
        try {
            proxy.getPlayer(UUID.fromString(id)).filter(Player::isActive).ifPresent(player -> {
                var text = new SocialText(templates.apply(player));
                var message = render(event, text);
                if (message == null) return;
                if (event.getKind() == us.jcedeno.nexus.proto.v1.SocialEventKind.SOCIAL_EVENT_KIND_PARTY_INVITE
                        && BedrockInvites.show(proxy, player, event.getGroupId(), text.render("bedrock-party-title"),
                            message, text.render("bedrock-party-accept"), text.render("bedrock-party-dismiss"))) return;
                player.sendMessage(message);
            });
        } catch (IllegalArgumentException ignored) {
            // A malformed recipient cannot affect delivery to the remaining UUIDs.
        }
    }

    private Component render(SocialEvent event, SocialText text) {
        String name = SocialText.name(event.getActor());
        return switch (event.getKind()) {
            case SOCIAL_EVENT_KIND_FRIEND_REQUEST -> text.friendRequest(event.getActor());
            case SOCIAL_EVENT_KIND_FRIEND_ACCEPTED -> text.render("social-friend-accepted", "name", name);
            case SOCIAL_EVENT_KIND_FRIEND_ONLINE -> text.render("social-presence-online", "name", name);
            case SOCIAL_EVENT_KIND_FRIEND_OFFLINE -> text.render("social-presence-offline", "name", name);
            case SOCIAL_EVENT_KIND_PRIVATE_MESSAGE -> text.dm("social-dm-from", event.getActor(), event.getText(), event.getEvidenceRef());
            case SOCIAL_EVENT_KIND_PARTY_INVITE -> text.partyInvite(event.getActor(), event.getGroupId());
            case SOCIAL_EVENT_KIND_PARTY_CHANGED -> text.render("social-party-change", "name", name, "action", event.getText());
            case SOCIAL_EVENT_KIND_PARTY_CHAT -> text.render("social-party-chat", "name", name, "message", event.getText());
            case SOCIAL_EVENT_KIND_GUILD_INVITE -> text.guildInvite(event.getActor(), event.getGroupId(), event.getText());
            case SOCIAL_EVENT_KIND_GUILD_JOIN_REQUEST -> text.guildRequest(event.getActor(), event.getText());
            case SOCIAL_EVENT_KIND_GUILD_CHANGED -> text.render("social-guild-change", "name", name, "action", event.getText());
            case SOCIAL_EVENT_KIND_GUILD_CHAT -> text.render("social-guild-chat", "tag", event.getGuildTag(),
                    "name", name, "message", event.getText());
            default -> null;
        };
    }

    @Override public void close() {
        subscription.close();
        client.close();
    }
}
