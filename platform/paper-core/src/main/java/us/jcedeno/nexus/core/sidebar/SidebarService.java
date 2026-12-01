package us.jcedeno.nexus.core.sidebar;

import java.util.List;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

/**
 * Per-player sidebars built on the native scoreboard API (blank number format, team-prefix lines so
 * updates never flicker). Up to 15 lines.
 */
public interface SidebarService {
    /** Install a sidebar whose title/lines are recomputed every {@code periodTicks}. */
    void show(Player player, Function<Player, Component> title, Function<Player, List<Component>> lines, long periodTicks);
    void hide(Player player);
}
