package us.jcedeno.nexus.survival;

import com.destroystokyo.paper.event.profile.ProfileWhitelistVerifyEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.UUID;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.server.ServerListPingEvent;
import us.jcedeno.nexus.proto.v1.Visibility;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import us.jcedeno.nexus.core.scheduler.Schedulers;

final class VisitorSafety implements Listener {
    private final SurvivalPlugin plugin;

    VisitorSafety(SurvivalPlugin plugin) { this.plugin = plugin; }

    private boolean protectedBlock(Player player, Block block) {
        if (block == null || plugin.directory.roles().of(player.getUniqueId()) != Roles.Role.VISITOR) return false;
        int radius = plugin.getConfig().getInt("world.spawn");
        if (radius <= 0) return false;
        var spawn = block.getWorld().getSpawnLocation();
        return Math.abs(block.getX() - spawn.getBlockX()) <= radius && Math.abs(block.getZ() - spawn.getBlockZ()) <= radius;
    }

    @EventHandler(ignoreCancelled = true)
    void breakBlock(BlockBreakEvent event) {
        if (protectedBlock(event.getPlayer(), event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    void placeBlock(BlockPlaceEvent event) {
        if (protectedBlock(event.getPlayer(), event.getBlockPlaced())) {
            event.setCancelled(true);
        } else if (event instanceof BlockMultiPlaceEvent placement && placement.getReplacedBlockStates().stream()
            .anyMatch(state -> protectedBlock(event.getPlayer(), state.getBlock()))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    void interact(PlayerInteractEvent event) {
        if (protectedBlock(event.getPlayer(), event.getClickedBlock())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    void empty(PlayerBucketEmptyEvent event) {
        if (protectedBlock(event.getPlayer(), event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    void fill(PlayerBucketFillEvent event) {
        if (protectedBlock(event.getPlayer(), event.getBlock())) event.setCancelled(true);
    }

    @EventHandler
    void ping(ServerListPingEvent event) {
        String motd = plugin.directory.confirmed().getMotd();
        if (!motd.isBlank()) event.motd(Component.text(motd));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    void ownerLogin(AsyncPlayerPreLoginEvent event) {
        UUID id = event.getUniqueId();
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED
            || plugin.directory.roles().of(id) != Roles.Role.OWNER) return;
        // Finish on the login worker before Paper checks its local ban list on the main thread.
        Schedulers.sync(plugin, () -> {
            if (plugin.directory.roles().of(id) == Roles.Role.OWNER) plugin.moderation.pardonOwner(id);
        }).join();
    }

    @EventHandler
    void privateDevWorld(AsyncPlayerPreLoginEvent event) {
        if (!plugin.api.standalone() || plugin.directory.confirmed().getVisibility() != Visibility.VISIBILITY_PRIVATE) return;
        Roles roles = plugin.directory.roles();
        // An unclaimed standalone world still needs its first owner.
        if (roles.owner() != null && roles.of(event.getUniqueId()) == Roles.Role.VISITOR
            && event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, plugin.msg(Audience.empty(), "private-world"));
        }
    }

    @EventHandler
    void whitelist(ProfileWhitelistVerifyEvent event) {
        if (event.isWhitelistEnabled() && plugin.directory.roles().of(event.getPlayerProfile().getId()) != Roles.Role.VISITOR) {
            event.setWhitelisted(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    void blocked(ProfileWhitelistVerifyEvent event) {
        if (!event.isWhitelistEnabled() || event.isWhitelisted() || event.isOp()) return;
        String name = event.getPlayerProfile().getName();
        Schedulers.sync(plugin, () -> {
            var owner = plugin.directory.roles().owner();
            if (owner == null) return;
            Player recipient = Bukkit.getPlayer(owner);
            if (recipient != null) recipient.sendMessage(plugin.msg(recipient, "blocked", "value", name));
            else {
                plugin.getConfig().set("last-denial." + owner, name);
                plugin.persist();
            }
        });
    }

    @EventHandler(ignoreCancelled = true)
    void chat(AsyncChatEvent event) {
        if (!plugin.world.filterEnabled) return;
        var provider = Bukkit.getServicesManager().load(ChatFilter.class);
        if (provider != null && !provider.allows(event.getPlayer().getUniqueId(), event.message())) {
            event.setCancelled(true);
            Schedulers.sync(plugin, () -> plugin.notice(event.getPlayer(), "filtered"));
        }
    }
}
