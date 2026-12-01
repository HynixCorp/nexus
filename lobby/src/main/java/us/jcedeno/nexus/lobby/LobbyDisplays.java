package us.jcedeno.nexus.lobby;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import us.jcedeno.nexus.proto.v1.LeaderboardEntry;
import us.jcedeno.nexus.proto.v1.LeaderboardRequest;

/** Renders configured interactable game selectors and ranked results inside loaded lobby chunks. */
final class LobbyDisplays implements Listener {
    private final LobbyPlugin plugin;
    private final Map<String, Npc> npcs = new HashMap<>();
    private final Map<String, TextDisplay> displays = new HashMap<>();
    private final Map<Board, List<LeaderboardEntry>> boards = new HashMap<>();
    private final Set<Board> loading = new HashSet<>();
    private final Map<UUID, Long> lastInteractions = new HashMap<>();
    private long lastBoardPoll;
    private int configGeneration;

    private record Npc(Entity actor, TextDisplay title, String game) {}
    private record Board(String game, String stat, int limit) {}

    LobbyDisplays(LobbyPlugin plugin) { this.plugin = plugin; }

    void tick() {
        var audience = Bukkit.getConsoleSender();
        ConfigurationSection selectors = plugin.getConfig().getConfigurationSection("npcs");
        if (selectors != null) for (String id : selectors.getKeys(false)) {
            ConfigurationSection selector = selectors.getConfigurationSection(id);
            if (selector == null) continue;
            Location position = renderLocation(selector);
            String game = selector.getString("game", "");
            LobbyUi.Game selected = plugin.ui.games().stream().filter(option -> option.id().equals(game)).findFirst().orElse(null);
            if (position == null || selected == null) continue;
            Npc npc = npcs.get(id);
            if (npc == null || !npc.actor().isValid() || !npc.title().isValid()) {
                if (npc != null) remove(npc);
                npc = spawn(position, game, selector.getString("entity", "mannequin").equalsIgnoreCase("armor-stand"));
                npcs.put(id, npc);
            }
            int players = 0;
            int queued = 0;
            for (String mode : plugin.network.modes(selected)) {
                var counts = plugin.network.queue(game, mode);
                players += counts.getPlayersInGame();
                queued += counts.getPlayersQueued();
            }
            set(npc.title(), plugin.ui.text(audience, "world.selector", "game", selected.name(),
                "playing", Integer.toString(players), "queued", Integer.toString(queued)));
        }

        lastInteractions.values().removeIf(tick -> Bukkit.getCurrentTick() - tick > 20);
        long now = System.nanoTime();
        boolean poll = now >= lastBoardPoll;
        if (poll) {
            int seconds = Math.max(10, plugin.getConfig().getInt("refresh.leaderboard-seconds", 30));
            lastBoardPoll = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        }
        ConfigurationSection configured = plugin.getConfig().getConfigurationSection("leaderboards");
        if (configured == null) return;
        for (String id : configured.getKeys(false)) {
            ConfigurationSection hologram = configured.getConfigurationSection(id);
            if (hologram == null) continue;
            Location position = renderLocation(hologram);
            if (position == null) continue;
            String game = hologram.getString("game", "uhc");
            Board board = new Board(game, hologram.getString("stat", "wins"), Math.clamp(hologram.getInt("entries", 5), 1, 10));
            TextDisplay display = displays.get(id);
            if (display == null || !display.isValid()) {
                display = text(position);
                displays.put(id, display);
            }
            List<LeaderboardEntry> entries = boards.get(board);
            if ((poll || entries == null) && loading.add(board)) load(board);
            Component rendered = plugin.ui.text(audience, "stats.ranking", "game", plugin.ui.gameName(board.game()),
                "stat", LobbyUi.label(board.stat()));
            if (entries == null || entries.isEmpty()) {
                rendered = rendered.append(Component.newline()).append(plugin.ui.text(audience,
                    entries == null ? "nav.loading" : "stats.leaderboard-empty"));
            } else for (LeaderboardEntry entry : entries) {
                rendered = rendered.append(Component.newline()).append(plugin.playerMenus.ranked(audience, entry));
            }
            set(display, rendered);
        }
    }

    private void load(Board board) {
        int generation = configGeneration;
        plugin.backend.rpc().leaderboard(LeaderboardRequest.newBuilder().setGameType(board.game()).setStatKey(board.stat())
            .setLimit(board.limit()).build()).whenComplete((result, error) -> plugin.main(() -> {
                if (generation != configGeneration) return;
                loading.remove(board);
                if (error == null) boards.put(board, result.getEntriesList());
                else boards.putIfAbsent(board, List.of());
            }));
    }

    void reset() {
        npcs.values().forEach(LobbyDisplays::remove);
        displays.values().forEach(Entity::remove);
        npcs.clear();
        displays.clear();
        boards.clear();
        loading.clear();
        configGeneration++;
        lastBoardPoll = 0;
    }

    private Location renderLocation(ConfigurationSection section) {
        Location at = plugin.world.location(section);
        if (at == null || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) return null;
        if (section.getBoolean("snap-to-ground", false)) {
            at.setY(at.getWorld().getHighestBlockYAt(at) + 1 + section.getDouble("height", 0));
        }
        return at;
    }

    private Npc spawn(Location at, String game, boolean armorStand) {
        Entity actor = null;
        if (!armorStand) {
            try {
                actor = at.getWorld().spawn(at, Mannequin.class, mannequin -> {
                    mannequin.setImmovable(true);
                    mannequin.setGravity(false);
                    mannequin.setInvulnerable(true);
                    mannequin.setCollidable(false);
                    mannequin.setPersistent(false);
                    mannequin.setDescription(Component.empty());
                });
            } catch (IllegalArgumentException | UnsupportedOperationException | LinkageError ignored) {
                // Older implementations may expose the entity API without a usable mannequin factory.
            }
        }
        if (actor == null) {
            actor = at.getWorld().spawn(at, ArmorStand.class, stand -> {
                stand.setGravity(false);
                stand.setInvulnerable(true);
                stand.setArms(true);
                stand.setCollidable(false);
                stand.setPersistent(false);
            });
        }
        return new Npc(actor, text(at.clone().add(0, 2.2, 0)), game);
    }

    private static TextDisplay text(Location at) {
        return at.getWorld().spawn(at, TextDisplay.class, display -> {
            display.setBillboard(Display.Billboard.CENTER);
            display.setShadowed(true);
            display.setLineWidth(220);
            display.setPersistent(false);
            display.setInvulnerable(true);
        });
    }

    private static void set(TextDisplay display, Component text) {
        if (!text.equals(display.text())) display.text(text);
    }

    private static void remove(Npc npc) {
        npc.actor().remove();
        npc.title().remove();
    }

    @EventHandler void click(PlayerInteractEntityEvent event) { interact(event); }
    @EventHandler void clickAt(PlayerInteractAtEntityEvent event) { interact(event); }

    private void interact(PlayerInteractEntityEvent event) {
        Npc npc = npcs.values().stream().filter(value -> value.actor().getUniqueId().equals(event.getRightClicked().getUniqueId()))
            .findFirst().orElse(null);
        if (npc == null) return;
        event.setCancelled(true);
        if (event.getHand() != EquipmentSlot.HAND) return;
        long tick = Bukkit.getCurrentTick();
        Long last = lastInteractions.put(event.getPlayer().getUniqueId(), tick);
        if (last != null && tick - last < 4) return;
        plugin.ui.sound(event.getPlayer(), "open");
        plugin.games.modes(event.getPlayer(), npc.game());
    }
}
