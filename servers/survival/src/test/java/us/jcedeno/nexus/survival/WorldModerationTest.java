package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.ban.BanListType;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.ban.ProfileBanList;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.permissions.PermissionAttachment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/** The menu and the commands share these checks, so each case covers both entry points. */
class WorldModerationTest {
    final SurvivalPlugin plugin = mock(SurvivalPlugin.class);
    final ProfileBanList bans = mock(ProfileBanList.class);
    final Player owner = player("Owner"), admin = player("Admin"), otherAdmin = player("OtherAdmin"),
        member = player("Member"), visitor = player("Visitor");
    MockedStatic<Bukkit> bukkit;
    WorldModeration moderation;

    private static Player player(String name) {
        Player player = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(true);
        return player;
    }

    private static PlayerProfile profile(Player player) {
        PlayerProfile profile = mock(PlayerProfile.class);
        UUID id = player.getUniqueId();
        String name = player.getName();
        when(profile.getId()).thenReturn(id);
        when(profile.getName()).thenReturn(name);
        return profile;
    }

    @BeforeEach void setup() {
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getBanList(BanListType.PROFILE)).thenReturn(bans);
        for (Player online : new Player[] {owner, admin, otherAdmin, member, visitor}) {
            UUID id = online.getUniqueId();
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(online);
        }
        plugin.directory = mock(ServerDirectory.class);
        var roles = new Roles(owner.getUniqueId(),
            Set.of(admin.getUniqueId(), otherAdmin.getUniqueId(), member.getUniqueId()),
            Set.of(admin.getUniqueId(), otherAdmin.getUniqueId()));
        when(plugin.directory.roles()).thenReturn(roles);
        when(plugin.admin(any())).thenAnswer(call ->
            plugin.directory.roles().of(call.<Player>getArgument(0).getUniqueId()).managesWorld());
        when(plugin.msg(any(), anyString(), any(Object[].class))).thenAnswer(call -> Component.text(call.<String>getArgument(1)));
        moderation = new WorldModeration(plugin);
    }

    @AfterEach void close() { bukkit.close(); }

    private void verifyTold(CommandSender sender, String key) {
        verify(plugin).msg(eq(sender), eq(key), any(Object[].class));
    }

    @Test void anAdminCannotBanOrKickTheOwnerOrAnotherAdmin() {
        for (Player target : new Player[] {owner, otherAdmin}) {
            assertThat(moderation.ban(admin, profile(target), "griefing")).isFalse();
            assertThat(moderation.kick(admin, target, "griefing")).isFalse();
            verify(target, never()).kick(any(Component.class));
        }
        verifyNoInteractions(bans);
        verify(plugin, times(4)).msg(eq(admin), eq("protected-admin"), any(Object[].class));
    }

    @Test void anAdminCannotPardonAProfileTheOwnerBannedWhileItStillManagesTheWorld() {
        var banned = profile(otherAdmin);
        when(bans.isBanned(banned)).thenReturn(true);
        assertThat(moderation.pardon(admin, banned)).isFalse();
        verify(bans, never()).pardon(any(PlayerProfile.class));
        assertThat(moderation.pardon(owner, banned)).isTrue();
        verify(bans).pardon(banned);
    }

    @Test void theOwnerCanBanAndKickAnAdminButNobodyActsOnThemselves() {
        var target = profile(admin);
        assertThat(moderation.ban(owner, target, " griefing ")).isTrue();
        verify(bans).addBan(target, "griefing", (Instant) null, "Owner");
        verify(admin).kick(any(Component.class));
        assertThat(moderation.kick(owner, otherAdmin, "")).isTrue();
        verify(otherAdmin).kick(any(Component.class));
        verifyTold(otherAdmin, "kicked");

        assertThat(moderation.ban(owner, profile(owner), "oops")).isFalse();
        assertThat(moderation.kick(admin, admin, "oops")).isFalse();
        verifyTold(owner, "protected-self");
        verifyTold(admin, "protected-self");
        verify(bans, times(1)).addBan(any(PlayerProfile.class), anyString(), (Instant) any(), anyString());
    }

    @Test void anAdminModeratesMembersAndVisitorsIncludingOfflineProfiles() {
        var offline = mock(PlayerProfile.class);
        UUID offlineId = UUID.randomUUID();
        when(offline.getId()).thenReturn(offlineId);
        when(offline.getName()).thenReturn("Offline");
        assertThat(moderation.ban(admin, offline, "")).isTrue();
        verify(bans).addBan(offline, "default-reason", (Instant) null, "Admin");
        verifyTold(admin, "ban-done");

        assertThat(moderation.ban(admin, profile(member), "spam")).isTrue();
        verify(member).kick(any(Component.class));
        verifyTold(member, "banned");
        assertThat(moderation.kick(admin, visitor, "spam")).isTrue();
        verify(visitor).kick(any(Component.class));

        when(bans.isBanned(offline)).thenReturn(true);
        assertThat(moderation.pardon(admin, offline)).isTrue();
        verify(bans).pardon(offline);
        assertThat(moderation.pardon(admin, profile(visitor))).isFalse();
        verifyTold(admin, "not-banned");
    }

    @Test void membersVisitorsAndCommandBlocksHaveNoLocalModeration() {
        var block = mock(BlockCommandSender.class);
        for (CommandSender sender : new CommandSender[] {member, visitor, block}) {
            assertThat(moderation.manager(sender)).isFalse();
            assertThat(moderation.ban(sender, profile(visitor), "spam")).isFalse();
            assertThat(moderation.kick(sender, visitor, "spam")).isFalse();
            assertThat(moderation.pardon(sender, profile(visitor))).isFalse();
            verify(plugin, times(3)).msg(eq(sender), eq("not-manager"), any(Object[].class));
        }
        verifyNoInteractions(bans);
        verify(visitor, never()).kick(any(Component.class));
    }

    @Test void aDemotedAdminLosesModerationOnTheNextRosterSnapshot() {
        assertThat(moderation.manager(admin)).isTrue();
        var demoted = new Roles(owner.getUniqueId(), Set.of(admin.getUniqueId()), Set.of());
        when(plugin.directory.roles()).thenReturn(demoted);
        assertThat(moderation.manager(admin)).isFalse();
        assertThat(moderation.kick(admin, visitor, "spam")).isFalse();
        verify(visitor, never()).kick(any(Component.class));
    }

    @Test void theHostConsoleIsNotBoundByWorldRoles() {
        var console = mock(ConsoleCommandSender.class);
        when(console.getName()).thenReturn("CONSOLE");
        var target = profile(owner);
        assertThat(moderation.manager(console)).isTrue();
        assertThat(moderation.ban(console, target, "abuse")).isTrue();
        verify(bans).addBan(target, "abuse", (Instant) null, "CONSOLE");
    }

    @Test void rejectsOverlongReasonsAndUnresolvedProfiles() {
        assertThat(moderation.ban(admin, profile(member), "x".repeat(WorldModeration.MAX_REASON + 1))).isFalse();
        verifyTold(admin, "reason-long");
        assertThat(moderation.ban(admin, mock(PlayerProfile.class), "spam")).isFalse();
        verifyTold(admin, "unknown-player");
        verifyNoInteractions(bans);
        verify(member, never()).kick(any(Component.class));
        assertThat(moderation.ban(admin, profile(member), "x".repeat(WorldModeration.MAX_REASON))).isTrue();
    }

    @Test void delegatedToolsCheckTheRosterBeforeActingAndOnlyMoveTheSender() {
        for (Player protectedPlayer : new Player[] {owner, otherAdmin}) {
            assertThat(moderation.teleportTo(admin, protectedPlayer)).isFalse();
            assertThat(moderation.whitelist(admin, profile(protectedPlayer), false)).isFalse();
            assertThat(moderation.whitelist(admin, profile(protectedPlayer), true)).isFalse();
            UUID id = protectedPlayer.getUniqueId();
            bukkit.verify(() -> Bukkit.getOfflinePlayer(id), never());
        }
        var destination = mock(Location.class);
        when(visitor.getLocation()).thenReturn(destination);
        when(admin.teleport(destination, TeleportCause.COMMAND)).thenReturn(true);
        assertThat(moderation.teleportTo(admin, visitor)).isTrue();
        verify(admin).teleport(destination, TeleportCause.COMMAND);
        assertThat(moderation.setOwnMode(admin, GameMode.CREATIVE)).isTrue();
        verify(admin).setGameMode(GameMode.CREATIVE);
        assertThat(moderation.setOwnMode(visitor, GameMode.CREATIVE)).isFalse();
        verify(visitor, never()).setGameMode(any());
        UUID visitorId = visitor.getUniqueId();
        var offline = mock(OfflinePlayer.class);
        bukkit.when(() -> Bukkit.getOfflinePlayer(visitorId)).thenReturn(offline);
        assertThat(moderation.whitelist(admin, profile(visitor), false)).isTrue();
        verify(offline).setWhitelisted(false);
    }

    @Test void demotedOwnerImmediatelyLosesVanillaTargetPermissions() {
        var grants = new WorldPermissions();
        var full = mock(PermissionAttachment.class);
        var delegated = mock(PermissionAttachment.class);
        when(owner.addAttachment(plugin)).thenReturn(full, delegated);
        grants.apply(plugin, owner, Roles.Role.OWNER);
        verify(full).setPermission("minecraft.command.teleport", true);
        grants.apply(plugin, owner, Roles.Role.ADMIN);
        verify(owner).removeAttachment(full);
        for (var node : Set.of("teleport", "tp", "gamemode", "whitelist")) {
            verify(delegated, never()).setPermission("minecraft.command." + node, true);
        }
        verify(delegated).setPermission("minecraft.command.time", true);
        grants.apply(plugin, owner, Roles.Role.MEMBER);
        verify(owner).removeAttachment(delegated);
    }

    @Test void ownerLoginPardonsOnlyTheLocalOwnerBanAndKeepsOtherAdmissionChecks() {
        var ownerId = owner.getUniqueId();
        var ownerProfile = profile(owner);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        bukkit.when(() -> Bukkit.createProfile(ownerId)).thenReturn(ownerProfile);
        when(bans.isBanned(ownerProfile)).thenReturn(true, false);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(plugin.isEnabled()).thenReturn(true);
        plugin.moderation = moderation;
        var login = new VisitorSafety(plugin);
        var event = mock(AsyncPlayerPreLoginEvent.class);
        when(event.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.ALLOWED);
        UUID adminId = admin.getUniqueId();
        when(event.getUniqueId()).thenReturn(adminId);
        login.ownerLogin(event);
        verifyNoInteractions(bans);

        when(event.getUniqueId()).thenReturn(ownerId);
        login.ownerLogin(event);
        login.ownerLogin(event);
        verify(bans, times(2)).isBanned(ownerProfile);
        verify(bans).pardon(ownerProfile);
        verify(plugin.getLogger()).info(contains(ownerId.toString()));

        when(event.getLoginResult()).thenReturn(AsyncPlayerPreLoginEvent.Result.KICK_OTHER);
        login.ownerLogin(event);
        verifyNoMoreInteractions(bans);
        verify(event, never()).allow();
    }

    @Test void findsLocallyBannedProfilesByNameIgnoringCase() {
        var banned = profile(visitor);
        @SuppressWarnings("unchecked")
        org.bukkit.BanEntry<PlayerProfile> entry = mock(org.bukkit.BanEntry.class);
        when(entry.getBanTarget()).thenReturn(banned);
        when(bans.getEntries()).thenReturn(Set.of(entry));
        assertThat(moderation.banned("VISITOR")).contains(banned);
        assertThat(moderation.banned("Nobody")).isEmpty();
    }
}
