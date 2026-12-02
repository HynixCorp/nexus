package us.jcedeno.nexus.lobby;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

/** Configured lobby gameplay, hotbar, and connection presentation. */
final class LobbyWorld implements Listener {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;
    private final NamespacedKey hotbarKey;
    private final Map<UUID, Movement> movement = new HashMap<>();
    private final Set<UUID> hidden = new HashSet<>();
    private final Set<UUID> actionBar = new HashSet<>();
    private List<Pad> pads = List.of();

    private static final class Movement {
        boolean mustLand;
        long rearmAt;
        long nextPad;
    }

    private record Pad(Location location, Material block, double horizontal, double vertical, double radius) {}
    private record Tool(String key, int slot, Material material, Consumer<Player> action) {}

    LobbyWorld(LobbyPlugin plugin) {
        this.plugin = plugin;
        ui = plugin.ui;
        hotbarKey = new NamespacedKey(plugin, "tool");
        reload();
    }

    void reload() {
        List<Pad> updated = new ArrayList<>();
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("launch-pads");
        if (section != null) for (String name : section.getKeys(false)) {
            ConfigurationSection pad = section.getConfigurationSection(name);
            Location location = location(pad);
            if (location == null) continue;
            Material block = Material.matchMaterial(pad.getString("block", "LIGHT_WEIGHTED_PRESSURE_PLATE"));
            if (block == null || !block.isBlock()) continue;
            updated.add(new Pad(location, block, Math.clamp(pad.getDouble("horizontal", 2), 0, 6),
                Math.clamp(pad.getDouble("vertical", 0.9), 0, 3), Math.clamp(pad.getDouble("radius", 0.8), 0.2, 8)));
        }
        pads = List.copyOf(updated);
        for (Player player : Bukkit.getOnlinePlayers()) {
            updateFlight(player);
            if (plugin.players.session(player) != null) hotbar(player);
        }
    }

    void join(Player player) {
        movement.put(player.getUniqueId(), new Movement());
        plugin.players.join(player);
        if (!builder(player)) {
            player.setGameMode(GameMode.ADVENTURE);
            player.getInventory().clear();
            hotbar(player);
            player.getInventory().setHeldItemSlot(ui.hotbarSlot("games", 0));
        }
        if (plugin.preferences.hidden(player)) applyVisibility(player, true);
        player.setFoodLevel(20);
        player.setSaturation(20);
        respawn(player);
        updateFlight(player);
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (hidden.contains(viewer.getUniqueId())) viewer.hidePlayer(plugin, player);
        }
        player.showTitle(Title.title(ui.text(player, "welcome.title"), ui.text(player, "welcome.subtitle", "player", player.getName()),
            Title.Times.times(millis("in", 250), millis("stay", 1800), millis("out", 350))));
        ui.sound(player, "welcome");
        plugin.api.sidebars().show(player, viewer -> {
            var accent = plugin.displays.accent();
            return accent == null ? ui.text(viewer, "sidebar.title") : ui.text(viewer, "sidebar.themed").color(accent);
        }, this::sidebar, 20);
    }

    private Duration millis(String field, int fallback) {
        return Duration.ofMillis(Math.max(0, plugin.getConfig().getLong("welcome." + field + "-millis", fallback)));
    }

    void quit(Player player) {
        plugin.transfers.cancel(player, false);
        plugin.players.quit(player);
        plugin.parkour.quit(player);
        plugin.preferences.quit(player);
        plugin.social.quit(player);
        plugin.progression.forget(LobbyPlayers.id(player));
        plugin.rewards.forget(LobbyPlayers.id(player));
        plugin.api.sidebars().hide(player);
        ui.forgetDialog(player);
        movement.remove(player.getUniqueId());
        hidden.remove(player.getUniqueId());
        actionBar.remove(player.getUniqueId());
    }

    void hotbar(Player player) {
        if (builder(player)) return;
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < 9; slot++) {
            if (tool(inventory.getItem(slot)) != null) inventory.setItem(slot, null);
        }
        for (Tool tool : tools(player)) {
            ItemStack item = ui.icon("hotbar-" + tool.key(), tool.material(), ui.text(player, "tool." + tool.key()),
                List.of(ui.text(player, "help.tool." + tool.key())));
            item.editMeta(meta -> meta.getPersistentDataContainer().set(hotbarKey, PersistentDataType.STRING, tool.key()));
            inventory.setItem(ui.hotbarSlot(tool.key(), tool.slot()), item);
        }
    }

    void tick() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            var session = plugin.players.session(player);
            if (session == null) continue;
            updateFlight(player);
            var status = plugin.players.queueLine(player);
            Component link = plugin.link.countdown(player, session);
            if (link != null) {
                player.sendActionBar(link);
                actionBar.add(player.getUniqueId());
            } else if (!status.key().equals("queue.idle")) {
                player.sendActionBar(ui.text(player, status.key(), status.arguments()));
                actionBar.add(player.getUniqueId());
            } else if (actionBar.remove(player.getUniqueId())) {
                player.sendActionBar(Component.empty());
            }
            player.sendPlayerListHeaderAndFooter(ui.text(player, "tab.header"),
                ui.text(player, "tab.footer", "players", Integer.toString(online()), "lobby", plugin.api.context().displayName()));
        }
    }

    void stop() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            plugin.api.sidebars().hide(player);
            player.sendPlayerListHeaderAndFooter(Component.empty(), Component.empty());
            if (actionBar.contains(player.getUniqueId())) player.sendActionBar(Component.empty());
            if (!builder(player) && player.getGameMode() == GameMode.ADVENTURE) player.setAllowFlight(false);
            for (Player other : Bukkit.getOnlinePlayers()) {
                if (hidden.contains(player.getUniqueId())) player.showPlayer(plugin, other);
            }
        }
    }

    private int online() {
        return Math.max(Bukkit.getOnlinePlayers().size(), plugin.network.players());
    }

    private List<Component> sidebar(Player player) {
        var session = plugin.players.session(player);
        String plan = session == null || session.profile == null
            ? ui.plain(player, "sidebar.loading") : LobbyUi.label(session.profile.getPlan());
        var status = plugin.players.queueLine(player);
        return List.of(ui.text(player, "sidebar.plan", "plan", plan), ui.text(player, "sidebar.online", "players", Integer.toString(online())),
            plugin.store.walletLine(player), ui.text(player, status.key(), status.arguments()), ui.text(player, "sidebar.domain", "domain",
                plugin.getConfig().getString("play-domain", "play.example.com")));
    }

    private List<Tool> tools(Player player) {
        List<Tool> tools = new ArrayList<>(List.of(
            new Tool("games", 0, Material.COMPASS, plugin.games::home),
            new Tool("browser", 1, Material.SPYGLASS, p -> plugin.directory.open(p, DirectoryQuery.Scope.PUBLIC, null)),
            new Tool("personal", 2, Material.CHEST, p -> plugin.directory.open(p, DirectoryQuery.Scope.PERSONAL, null)),
            new Tool("create", 3, Material.CRAFTING_TABLE, p -> plugin.forms.templates(p, false, null)),
            new Tool("profile", 4, Material.PLAYER_HEAD, plugin.playerMenus::profile),
            new Tool("lobbies", 5, Material.END_CRYSTAL, p -> plugin.games.lobbies(p, 0)),
            new Tool("party", 6, Material.BOOK, plugin.social::home),
            new Tool(hidden.contains(player.getUniqueId()) ? "hidden" : "visible", 8,
                hidden.contains(player.getUniqueId()) ? Material.GRAY_DYE : Material.LIME_DYE, this::visibility)));
        var session = plugin.players.session(player);
        if (session != null && session.queue.phase() == QueueState.Phase.QUEUED) {
            tools.add(new Tool("leave", 7, Material.BARRIER, plugin.players::dequeue));
        } else {
            tools.add(new Tool("wardrobe", 7, Material.ARMOR_STAND, plugin::wardrobe));
        }
        return tools;
    }

    private void visibility(Player player) {
        boolean hide = !hidden.contains(player.getUniqueId());
        applyVisibility(player, hide);
        plugin.preferences.setHidden(player, hide);
        ui.say(player, hide ? "visibility.players-hidden" : "visibility.players-shown");
        ui.sound(player, "success");
    }

    void applyVisibility(Player player, boolean hide) {
        boolean changed = hide ? hidden.add(player.getUniqueId()) : hidden.remove(player.getUniqueId());
        if (!changed) return;
        for (Player other : Bukkit.getOnlinePlayers()) {
            if (player == other) continue;
            if (hide) player.hidePlayer(plugin, other);
            else player.showPlayer(plugin, other);
        }
        hotbar(player);
    }

    Location spawn() {
        var section = plugin.getConfig().getConfigurationSection("spawn");
        Location configured = section == null ? null : absoluteLocation(section, configuredWorld(section));
        if (configured != null) return configured;
        return Bukkit.getWorlds().getFirst().getSpawnLocation();
    }

    Location location(ConfigurationSection section) {
        if (section == null) return null;
        if (section.getBoolean("relative", false)) {
            Location origin = spawn();
            if (!section.getString("world", "").isBlank() && configuredWorld(section) != origin.getWorld()) return null;
            origin.add(section.getDouble("x"), section.getDouble("y"), section.getDouble("z"));
            origin.setYaw((float) section.getDouble("yaw"));
            origin.setPitch((float) section.getDouble("pitch"));
            return origin;
        }
        return absoluteLocation(section, configuredWorld(section));
    }

    private static World configuredWorld(ConfigurationSection section) {
        String name = section.getString("world", "");
        return name.isBlank() ? Bukkit.getWorlds().stream().findFirst().orElse(null) : Bukkit.getWorld(name);
    }

    private static Location absoluteLocation(ConfigurationSection section, World world) {
        if (world == null || !section.contains("x") || !section.contains("y") || !section.contains("z")) return null;
        return new Location(world, section.getDouble("x"), section.getDouble("y"), section.getDouble("z"),
            (float) section.getDouble("yaw"), (float) section.getDouble("pitch"));
    }

    void saveLocation(String key, Location location) {
        plugin.getConfig().set(key + ".relative", false);
        plugin.getConfig().set(key + ".world", location.getWorld().getName());
        plugin.getConfig().set(key + ".x", location.getX());
        plugin.getConfig().set(key + ".y", location.getY());
        plugin.getConfig().set(key + ".z", location.getZ());
        plugin.getConfig().set(key + ".yaw", location.getYaw());
        plugin.getConfig().set(key + ".pitch", location.getPitch());
    }

    private void respawn(Player player) {
        player.setFallDistance(0);
        player.setVelocity(new Vector());
        player.teleportAsync(spawn()).thenAccept(success -> {
            if (success) plugin.main(() -> {
                if (player.isOnline()) player.setFallDistance(0);
            });
        });
    }

    private static boolean builder(Player player) {
        return player.hasPermission("nexus.lobby.build") && player.getGameMode() == GameMode.CREATIVE;
    }

    private String tool(ItemStack item) {
        return item == null || !item.hasItemMeta() ? null : item.getItemMeta().getPersistentDataContainer()
            .get(hotbarKey, PersistentDataType.STRING);
    }

    private boolean doubleJump(Player player) {
        return (plugin.parkour == null || !plugin.parkour.running(player)) && plugin.getConfig().getBoolean("double-jump.enabled", true) && player.getGameMode() == GameMode.ADVENTURE
            && !player.isInsideVehicle();
    }

    private void updateFlight(Player player) {
        if (player.getGameMode() != GameMode.ADVENTURE) return;
        Movement state = movement.get(player.getUniqueId());
        if (state != null && doubleJump(player) && onGround(player) && System.nanoTime() >= state.rearmAt) {
            state.mustLand = false;
            if (!player.getAllowFlight()) player.setAllowFlight(true);
        } else if (!doubleJump(player) && player.getAllowFlight()) {
            player.setAllowFlight(false);
        }
    }

    @EventHandler void onJoin(PlayerJoinEvent event) { join(event.getPlayer()); }
    @EventHandler void onQuit(PlayerQuitEvent event) { quit(event.getPlayer()); }
    @EventHandler void onRespawn(PlayerRespawnEvent event) { event.setRespawnLocation(spawn()); }

    @EventHandler(priority = EventPriority.HIGH)
    void onInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!builder(player)) event.setCancelled(true);
        if (event.getHand() != org.bukkit.inventory.EquipmentSlot.HAND ||
            (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK)) return;
        String key = tool(event.getItem());
        if (key == null) return;
        event.setCancelled(true);
        tools(player).stream().filter(tool -> tool.key().equals(key)).findFirst().ifPresent(tool -> {
            ui.sound(player, "open");
            tool.action().accept(player);
        });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void onMove(PlayerMoveEvent event) {
        if (!event.hasChangedPosition() || event instanceof PlayerTeleportEvent) return;
        Player player = event.getPlayer();
        if (plugin.parkour.running(player)) {
            Location checkpoint = plugin.parkour.move(player, event.getTo());
            if (checkpoint != null) event.setTo(checkpoint);
            return;
        }
        if (event.getTo().getY() < Math.max(event.getTo().getWorld().getMinHeight() - 6,
            plugin.getConfig().getDouble("void-y", -70))) {
            event.setTo(spawn());
            player.setFallDistance(0);
            return;
        }
        updateFlight(player);
        if (builder(player) || pads.isEmpty() || !onGround(player)) return;
        Movement state = movement.get(player.getUniqueId());
        long now = System.nanoTime();
        if (state == null || now < state.nextPad) return;
        Location feet = event.getTo();
        for (Pad pad : pads) {
            if (pad.location().getWorld() != feet.getWorld() || Math.abs(pad.location().getY() - feet.getY()) > 1.5) continue;
            double dx = pad.location().getX() - feet.getX();
            double dz = pad.location().getZ() - feet.getZ();
            if (dx * dx + dz * dz > pad.radius() * pad.radius()) continue;
            if (feet.getBlock().getType() != pad.block() && feet.clone().subtract(0, 0.25, 0).getBlock().getType() != pad.block()) continue;
            state.nextPad = now + TimeUnit.MILLISECONDS.toNanos(Math.max(100, plugin.getConfig().getLong("launch-pad-cooldown-millis", 1200)));
            launch(player, pad.location().getYaw(), pad.horizontal(), pad.vertical());
            break;
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void onFlight(PlayerToggleFlightEvent event) {
        Player player = event.getPlayer();
        if (player.getGameMode() != GameMode.ADVENTURE || !event.isFlying()) return;
        event.setCancelled(true);
        Movement state = movement.get(player.getUniqueId());
        if (state == null || !doubleJump(player) || state.mustLand) return;
        state.mustLand = true;
        state.rearmAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
            Math.max(150, plugin.getConfig().getLong("double-jump.rearm-millis", 450)));
        player.setFlying(false);
        player.setAllowFlight(false);
        launch(player, player.getLocation().getYaw(), Math.clamp(plugin.getConfig().getDouble("double-jump.horizontal", 0.95), 0, 6),
            Math.clamp(plugin.getConfig().getDouble("double-jump.vertical", 0.65), 0, 3));
    }

    private void launch(Player player, float yaw, double horizontal, double vertical) {
        double radians = Math.toRadians(yaw);
        player.setVelocity(new Vector(-Math.sin(radians) * horizontal, vertical, Math.cos(radians) * horizontal));
        ui.sound(player, "launch");
    }

    // Paper exposes the client's ground state here. It only controls lobby movement effects.
    @SuppressWarnings("deprecation")
    private static boolean onGround(Player player) {
        return player.isOnGround();
    }

    @EventHandler void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player) {
            event.setCancelled(true);
            if (event.getCause() == EntityDamageEvent.DamageCause.VOID) respawn(player);
        }
    }
    @EventHandler void onFood(FoodLevelChangeEvent event) { if (event.getEntity() instanceof Player) event.setCancelled(true); }
    @EventHandler void onBreak(BlockBreakEvent event) { if (!builder(event.getPlayer())) event.setCancelled(true); }
    @EventHandler void onPlace(BlockPlaceEvent event) { if (!builder(event.getPlayer())) event.setCancelled(true); }
    @EventHandler void onDrop(PlayerDropItemEvent event) { if (!builder(event.getPlayer())) event.setCancelled(true); }
    @EventHandler void onSwap(PlayerSwapHandItemsEvent event) { if (!builder(event.getPlayer())) event.setCancelled(true); }
    @EventHandler void onInteractEntity(PlayerInteractEntityEvent event) { if (!builder(event.getPlayer())) event.setCancelled(true); }
    @EventHandler void onInteractAtEntity(PlayerInteractAtEntityEvent event) { if (!builder(event.getPlayer())) event.setCancelled(true); }
    @EventHandler void onPortal(PlayerPortalEvent event) { event.setCancelled(true); }
    @EventHandler void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && !builder(player)) event.setCancelled(true);
    }
    @EventHandler void onEntityExplosion(EntityExplodeEvent event) { event.blockList().clear(); }
    @EventHandler void onBlockExplosion(BlockExplodeEvent event) { event.blockList().clear(); }
    @EventHandler void onInventory(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && !builder(player)
            && event.getClickedInventory() instanceof PlayerInventory) event.setCancelled(true);
    }
    @EventHandler void onDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && !builder(player)) event.setCancelled(true);
    }
}
