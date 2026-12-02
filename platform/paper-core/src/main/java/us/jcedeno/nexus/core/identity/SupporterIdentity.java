package us.jcedeno.nexus.core.identity;

import java.time.Instant;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.proto.v1.EconomyEntitlements;

/** The identity perks supplied by the player's active economy entitlement. */
record SupporterIdentity(Component prefix, TextColor chatColor, Instant expiresAt) {
    static final SupporterIdentity NONE = new SupporterIdentity(Component.empty(), null, null);

    static SupporterIdentity from(EconomyEntitlements value, Messages messages) {
        if (!value.hasSupporter()) return NONE;
        var supporter = value.getSupporter();
        var expiry = value.getSupporterExpiresAt();
        var color = supporter.getChatColor();
        return new SupporterIdentity(messages.parse(supporter.getPrefix()),
            color.startsWith("#") ? TextColor.fromHexString(color) : NamedTextColor.NAMES.value(color),
            value.hasSupporterExpiresAt() ? Instant.ofEpochSecond(expiry.getSeconds(), expiry.getNanos()) : null);
    }

    SupporterIdentity at(Instant now) {
        return expiresAt == null || now.isBefore(expiresAt) ? this : NONE;
    }
}
