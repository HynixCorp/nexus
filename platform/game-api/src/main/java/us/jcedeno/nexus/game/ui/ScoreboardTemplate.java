package us.jcedeno.nexus.game.ui;

import java.util.List;
import java.util.function.Function;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.sidebar.SidebarService;
import us.jcedeno.nexus.game.GameMessages;

/** Localized sidebar keys and dynamic tags shared by all viewers. */
public record ScoreboardTemplate(String titleKey, List<String> lineKeys, long periodTicks) {
    public ScoreboardTemplate {
        lineKeys = List.copyOf(lineKeys);
        if (lineKeys.size() > 15 || periodTicks < 1) throw new IllegalArgumentException("invalid sidebar settings");
    }

    public void show(SidebarService sidebars, GameMessages messages, Player viewer, Function<Player, TagResolver> values) {
        sidebars.show(viewer, p -> messages.text(p, titleKey, values.apply(p)), p -> {
            var tags = values.apply(p);
            return lineKeys.stream().map(key -> messages.text(p, key, tags)).toList();
        }, periodTicks);
    }
}
