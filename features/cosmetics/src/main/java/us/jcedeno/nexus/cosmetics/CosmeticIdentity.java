package us.jcedeno.nexus.cosmetics;

import java.util.UUID;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;

/**
 * Adventure decoration service registered by NexusCosmetics. Renderers can call it from chat threads.
 * Pass the player-name component before adding role prefixes or other authoritative decorations.
 */
public interface CosmeticIdentity {
    /** Decorates a player name with owned name colour and badge. */
    Component name(UUID subject, Audience viewer, Component name);

    /** Applies a chat colour to unstyled text in a player's message. */
    Component message(UUID subject, Audience viewer, Component message);
}
