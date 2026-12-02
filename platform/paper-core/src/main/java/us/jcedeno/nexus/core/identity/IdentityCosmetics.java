package us.jcedeno.nexus.core.identity;

import java.util.UUID;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;

/** Supplies cosmetic styling from an already loaded, thread-safe cache. */
public interface IdentityCosmetics {
    /** Cosmetic styling visible to this viewer. Either field can be null. */
    record Style(TextColor nameColor, Component title) {
        /** Style with no owned or visible cosmetics. */
        public static final Style NONE = new Style(null, null);
    }

    /** Returns the subject's visible name colour and title. Called from chat threads as well as the server thread. */
    Style style(UUID subject, Audience viewer);

    /** Applies viewer-specific style to chat message text. */
    default Component message(UUID subject, Audience viewer, Component message) {
        return message;
    }
}
