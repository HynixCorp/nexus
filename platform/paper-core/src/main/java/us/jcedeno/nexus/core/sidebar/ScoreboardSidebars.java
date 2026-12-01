package us.jcedeno.nexus.core.sidebar;

import io.papermc.paper.scoreboard.numbers.NumberFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

/** Paper-native per-player scoreboards with stable team entries. */
public final class ScoreboardSidebars implements SidebarService, Listener, AutoCloseable {
    private static final int MAX_LINES = 15;
    private final Plugin plugin;
    private final Map<UUID, Sidebar> active = new HashMap<>();

    /** Registers sidebar cleanup for players who disconnect. */
    public ScoreboardSidebars(Plugin plugin) {
        this.plugin = plugin;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public void show(Player player, Function<Player, Component> title, Function<Player, List<Component>> lines, long periodTicks) {
        sync(() -> {
            if (!player.isOnline()) return;
            Sidebar current = active.get(player.getUniqueId());
            if (current == null || player.getScoreboard() != current.board) {
                if (current != null) current.stop(false);
                current = new Sidebar(player);
                active.put(player.getUniqueId(), current);
            }
            current.update(title, lines, periodTicks);
        });
    }

    @Override
    public void hide(Player player) {
        sync(() -> remove(player, true));
    }

    @Override
    public void close() {
        sync(() -> {
            active.values().forEach(sidebar -> sidebar.stop(true));
            active.clear();
            HandlerList.unregisterAll(this);
        });
    }

    @EventHandler
    private void onQuit(PlayerQuitEvent event) {
        remove(event.getPlayer(), true);
    }

    private void remove(Player player, boolean restore) {
        Sidebar sidebar = active.remove(player.getUniqueId());
        if (sidebar != null) sidebar.stop(restore);
    }

    private void sync(Runnable action) {
        if (Bukkit.isPrimaryThread()) action.run();
        else if (plugin.isEnabled()) plugin.getServer().getScheduler().runTask(plugin, action);
    }

    private final class Sidebar {
        private final Player player;
        private final Scoreboard previous;
        private final Scoreboard board;
        private final Objective objective;
        private final String[] entries = new String[MAX_LINES];
        private final Team[] teams = new Team[MAX_LINES];
        private final Component[] prefixes = new Component[MAX_LINES];
        private Component currentTitle = Component.empty();
        private BukkitTask task;
        private int count;

        private Sidebar(Player player) {
            this.player = player;
            previous = player.getScoreboard();
            board = java.util.Objects.requireNonNull(plugin.getServer().getScoreboardManager()).getNewScoreboard();
            objective = board.registerNewObjective("nexus", Criteria.DUMMY, currentTitle);
            objective.numberFormat(NumberFormat.blank());
            objective.setDisplaySlot(DisplaySlot.SIDEBAR);
            for (int line = 0; line < MAX_LINES; line++) {
                entries[line] = "§" + Integer.toHexString(line);
                teams[line] = board.registerNewTeam("line_" + line);
                teams[line].addEntry(entries[line]);
            }
        }

        private void update(Function<Player, Component> title, Function<Player, List<Component>> lines, long period) {
            if (task != null) task.cancel();
            Runnable redraw = () -> {
                try {
                    render(title.apply(player), lines.apply(player));
                } catch (RuntimeException e) {
                    if (task != null) task.cancel();
                    plugin.getLogger().log(Level.WARNING, "Nexus sidebar render failed", e);
                }
            };
            redraw.run();
            if (player.getScoreboard() != board) player.setScoreboard(board);
            task = period > 0 ? plugin.getServer().getScheduler().runTaskTimer(plugin, redraw, period, period) : null;
        }

        private void render(Component title, List<Component> lines) {
            if (!currentTitle.equals(title)) {
                objective.displayName(title);
                currentTitle = title;
            }
            int size = Math.min(MAX_LINES, lines.size());
            for (int line = 0; line < size; line++) {
                Component prefix = lines.get(line);
                if (!prefix.equals(prefixes[line])) {
                    teams[line].prefix(prefix);
                    prefixes[line] = prefix;
                }
                if (line >= count) objective.getScore(entries[line]).setScore(MAX_LINES - line);
            }
            for (int line = size; line < count; line++) board.resetScores(entries[line]);
            count = size;
        }

        private void stop(boolean restore) {
            if (task != null) task.cancel();
            if (restore && player.getScoreboard() == board) player.setScoreboard(previous);
        }
    }
}
