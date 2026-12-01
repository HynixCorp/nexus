package us.jcedeno.nexus.survival;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.ban.BanListType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import us.jcedeno.nexus.core.scheduler.Schedulers;

/**
 * Role-aware local bans, kicks and pardons. The menu and the commands both act through this class,
 * so every path applies the same target checks immediately before changing anything.
 */
final class WorldModeration {
    /** Longest accepted ban or kick reason, in characters. */
    static final int MAX_REASON = 120;
    private final SurvivalPlugin plugin;

    WorldModeration(SurvivalPlugin plugin) { this.plugin = plugin; }

    /** The server console and RCON belong to the host and are not bound by world roles. */
    private static boolean host(CommandSender sender) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
    }

    /** Whether the sender may use local moderation at all. */
    boolean manager(CommandSender sender) {
        return host(sender) || sender instanceof Player player && plugin.admin(player);
    }

    /** Returns the message key explaining why the sender may not act against the target, if any. */
    Optional<String> denial(CommandSender sender, UUID target) {
        if (host(sender)) return Optional.empty();
        if (!(sender instanceof Player player) || !plugin.admin(player)) return Optional.of("not-manager");
        return switch (plugin.directory.roles().moderation(player.getUniqueId(), target)) {
            case ALLOWED -> Optional.empty();
            case NOT_MANAGER -> Optional.of("not-manager");
            case SELF -> Optional.of("protected-self");
            case PROTECTED -> Optional.of("protected-admin");
        };
    }

    private boolean refused(CommandSender sender, UUID target) {
        var denial = target == null ? Optional.of("unknown-player") : denial(sender, target);
        denial.ifPresent(key -> sender.sendMessage(plugin.msg(sender, key)));
        return denial.isPresent();
    }

    private Optional<String> reason(CommandSender sender, String raw) {
        String reason = raw == null ? "" : raw.strip();
        if (reason.length() > MAX_REASON) {
            sender.sendMessage(plugin.msg(sender, "reason-long", "max", MAX_REASON));
            return Optional.empty();
        }
        if (!reason.isEmpty()) return Optional.of(reason);
        return Optional.of(PlainTextComponentSerializer.plainText().serialize(plugin.msg(sender, "default-reason")));
    }

    private static String label(PlayerProfile profile) {
        return profile.getName() == null ? String.valueOf(profile.getId()) : profile.getName();
    }

    /** Bans a profile from this world and disconnects it when online. Returns whether the ban was applied. */
    boolean ban(CommandSender sender, PlayerProfile profile, String rawReason) {
        if (refused(sender, profile.getId())) return false;
        var reason = reason(sender, rawReason);
        if (reason.isEmpty()) return false;
        Bukkit.getBanList(BanListType.PROFILE).addBan(profile, reason.get(), (Instant) null, sender.getName());
        Player online = Bukkit.getPlayer(profile.getId());
        if (online != null) online.kick(plugin.msg(online, "banned", "value", reason.get()));
        sender.sendMessage(plugin.msg(sender, "ban-done", "player", label(profile)));
        return true;
    }

    /** Disconnects an online player. Returns whether the player was kicked. */
    boolean kick(CommandSender sender, Player target, String rawReason) {
        if (refused(sender, target.getUniqueId())) return false;
        var reason = reason(sender, rawReason);
        if (reason.isEmpty()) return false;
        String name = target.getName();
        target.kick(plugin.msg(target, "kicked", "value", reason.get()));
        sender.sendMessage(plugin.msg(sender, "kick-done", "player", name));
        return true;
    }

    /** Lifts a local profile ban. Returns whether a ban was lifted. */
    boolean pardon(CommandSender sender, PlayerProfile profile) {
        if (refused(sender, profile.getId())) return false;
        var bans = Bukkit.getBanList(BanListType.PROFILE);
        if (!bans.isBanned(profile)) {
            sender.sendMessage(plugin.msg(sender, "not-banned"));
            return false;
        }
        bans.pardon(profile);
        sender.sendMessage(plugin.msg(sender, "pardon-done", "player", label(profile)));
        return true;
    }

    /** Moves only the sender, to an online player they may target. */
    boolean teleportTo(Player sender, Player destination) {
        if (refused(sender, destination.getUniqueId())) return false;
        // The destination is an online player's already-loaded chunk.
        return sender.teleport(destination.getLocation(), TeleportCause.COMMAND);
    }

    boolean setOwnMode(Player sender, GameMode mode) {
        if (!plugin.admin(sender)) return false;
        sender.setGameMode(mode);
        return true;
    }

    /** Rechecks both roles after any asynchronous profile lookup. */
    boolean whitelist(CommandSender sender, PlayerProfile profile, boolean add) {
        if (refused(sender, profile.getId())) return false;
        Bukkit.getOfflinePlayer(profile.getId()).setWhitelisted(add);
        sender.sendMessage(plugin.msg(sender, add ? "whitelist-added" : "whitelist-removed", "player", label(profile)));
        return true;
    }

    /** Clears a persisted local profile ban when the owner becomes known, including after restore. */
    void pardonOwner(UUID owner) {
        if (owner == null) return;
        var profile = Bukkit.createProfile(owner);
        var bans = Bukkit.getBanList(BanListType.PROFILE);
        if (bans.isBanned(profile)) {
            bans.pardon(profile);
            plugin.getLogger().info("Pardoned local profile ban for world owner " + owner);
        }
    }

    /** Finds the locally banned profile with this name, ignoring case. */
    Optional<PlayerProfile> banned(String name) {
        for (var entry : Bukkit.getBanList(BanListType.PROFILE).getEntries()) {
            if (entry.getBanTarget() instanceof PlayerProfile profile && profile.getId() != null
                && name.equalsIgnoreCase(profile.getName())) return Optional.of(profile);
        }
        return Optional.empty();
    }

    /**
     * Resolves a Minecraft username to a profile without blocking the server thread, preferring an
     * online player, then Paper's cache, then an asynchronous profile lookup.
     */
    void lookup(CommandSender sender, String name, Consumer<PlayerProfile> apply) {
        if (!name.matches("[a-zA-Z0-9_]{1,16}")) { sender.sendMessage(plugin.msg(sender, "unknown-player")); return; }
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) { apply.accept(online.getPlayerProfile()); return; }
        var cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) { apply.accept(Bukkit.createProfile(cached.getUniqueId(), name)); return; }
        sender.sendMessage(plugin.msg(sender, "looking"));
        Schedulers.onMain(plugin, Bukkit.createProfile(name).update(), (profile, error) -> {
            if (sender instanceof Player player && !player.isOnline()) return;
            if (error != null || profile == null || profile.getId() == null) sender.sendMessage(plugin.msg(sender, "unknown-player"));
            else apply.accept(profile);
        });
    }
}
