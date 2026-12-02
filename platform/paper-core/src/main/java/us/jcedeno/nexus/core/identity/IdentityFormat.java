package us.jcedeno.nexus.core.identity;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import us.jcedeno.nexus.core.roles.RoleDisplay;
import us.jcedeno.nexus.core.text.Messages;

final class IdentityFormat {
    enum Part { ROLE, RANK, NAME, GUILD }

    static final List<Part> DEFAULT_ORDER = List.of(Part.ROLE, Part.RANK, Part.NAME, Part.GUILD);
    private final Messages messages;
    private final List<Part> order;

    IdentityFormat(Messages messages, List<Part> order) {
        this.messages = messages;
        this.order = order;
    }

    static List<Part> order(List<String> configured) {
        if (configured.isEmpty()) return DEFAULT_ORDER;
        var result = new ArrayList<Part>();
        var seen = EnumSet.noneOf(Part.class);
        for (String raw : configured) {
            Part value = Part.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            if (!seen.add(value)) throw new IllegalArgumentException("Duplicate identity component " + raw);
            result.add(value);
        }
        if (!seen.contains(Part.NAME)) throw new IllegalArgumentException("Identity order must include name");
        return List.copyOf(result);
    }

    record Tags(Component role, boolean staff, SupporterIdentity supporter, String guild) {
        static final Tags EMPTY = new Tags(Component.empty(), false, SupporterIdentity.NONE, "");

        Tags withoutRole() {
            return new Tags(Component.empty(), staff, supporter, guild);
        }

        Component rank() {
            return supporter.at(Instant.now()).prefix();
        }
    }

    record NameTag(Component prefix, Component suffix, TextColor color) {
        private static final NameTag EMPTY = new NameTag(Component.empty(), Component.empty(), null);

        boolean empty() {
            return prefix.equals(Component.empty()) && suffix.equals(Component.empty()) && color == null;
        }
    }

    Component name(Audience viewer, Component name, Tags tags, IdentityCosmetics.Style cosmetic) {
        Component styled = cosmetic.nameColor() == null ? name : name.colorIfAbsent(cosmetic.nameColor());
        if (cosmetic.title() != null && styled.hoverEvent() == null) {
            styled = styled.hoverEvent(HoverEvent.showText(cosmetic.title()));
        }
        if (order.getFirst() == Part.ROLE && !tags.role().equals(Component.empty())) {
            // Keep the legacy role template (including locale and server overrides) around the composed name.
            var rest = tagRange(viewer, tags, styled, order.subList(1, order.size()));
            return role(viewer, tags.role(), rest);
        }
        return tagRange(viewer, tags, styled, order);
    }

    NameTag nameTag(Audience viewer, Tags tags, TextColor color) {
        // Most players have no prefix or suffix. Skip composition for every
        // viewer's scoreboard in that common case.
        if (tags.role().equals(Component.empty()) && tags.supporter().prefix().equals(Component.empty()) && tags.guild().isEmpty()) {
            return color == null ? NameTag.EMPTY : new NameTag(Component.empty(), Component.empty(), color);
        }
        int center = order.indexOf(Part.NAME);
        var before = tagRange(viewer, tags, Component.empty(), order.subList(0, center));
        var after = tagRange(viewer, tags, Component.empty(), order.subList(center + 1, order.size()));
        return new NameTag(before, after, color);
    }

    private Component tagRange(Audience viewer, Tags tags, Component name, List<Part> selected) {
        Component result = Component.empty();
        for (Part part : selected) {
            Component value = switch (part) {
                case ROLE -> tags.role().equals(Component.empty()) ? Component.empty() : role(viewer, tags.role(), Component.empty());
                case RANK -> tags.rank();
                case NAME -> name;
                case GUILD -> tags.guild().isEmpty() ? Component.empty()
                    : messages.translate(viewer, "nexuscore:identity.guild-tag", unparsed("tag", tags.guild()));
            };
            if (value.equals(Component.empty())) continue;
            result = result.equals(Component.empty()) ? value : Component.empty().append(result).append(value);
        }
        return result;
    }

    private Component role(Audience viewer, Component prefix, Component remaining) {
        return messages.translate(viewer, RoleDisplay.FORMAT_KEY, component("role", prefix), component("name", remaining));
    }
}
