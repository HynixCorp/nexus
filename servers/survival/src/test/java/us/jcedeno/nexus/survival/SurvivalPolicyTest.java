package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.*;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.Visibility;

class SurvivalPolicyTest {
    private static final UUID owner = UUID.randomUUID(), admin = UUID.randomUUID(), otherAdmin = UUID.randomUUID(),
        member = UUID.randomUUID(), visitor = UUID.randomUUID();
    private static final Roles ROSTER = new Roles(owner, Set.of(admin, otherAdmin, member), Set.of(admin, otherAdmin));

    @Test void ownershipAndMembershipMustPrecedeDelegation() {
        var roles = new Roles(owner, Set.of(admin, member, owner), Set.of(admin, owner));
        assertThat(roles.of(owner)).isEqualTo(Roles.Role.OWNER);
        assertThat(roles.of(admin)).isEqualTo(Roles.Role.ADMIN);
        assertThat(roles.of(member)).isEqualTo(Roles.Role.MEMBER);
        assertThat(new Roles(null, Set.of(), Set.of(admin)).of(admin)).isEqualTo(Roles.Role.VISITOR);
        assertThat(roles.of(null)).isEqualTo(Roles.Role.VISITOR);
    }

    @Test void adminPermissionsAreAnExplicitAllowlistWithoutVanillaRemovalCommands() {
        assertThat(Roles.Role.OWNER.permissions()).containsAll(Roles.Role.ADMIN.permissions()).contains(
            "minecraft.command.gamemode", "minecraft.command.teleport", "minecraft.command.tp", "minecraft.command.whitelist");
        assertThat(Roles.Role.ADMIN.permissions()).containsExactlyInAnyOrder(
            "minecraft.command.time", "minecraft.command.weather", "minecraft.command.banlist",
            "minecraft.command.gamerule", "minecraft.command.difficulty",
            "minecraft.command.worldborder");
        // A raw vanilla grant cannot tell an admin from the owner, so none of these may come back.
        assertThat(Roles.Role.ADMIN.permissions()).doesNotContain(
            "minecraft.command.ban", "minecraft.command.ban-ip", "minecraft.command.kick", "minecraft.command.pardon",
            "minecraft.command.pardon-ip", "minecraft.command.op", "minecraft.command.deop");
        assertThat(Roles.Role.MEMBER.permissions()).isEmpty();
        assertThat(Roles.Role.VISITOR.permissions()).isEmpty();
    }

    static Stream<Arguments> moderation() {
        return Stream.of(
            Arguments.of("admin against the owner", admin, owner, Roles.Moderation.PROTECTED),
            Arguments.of("admin against another admin", admin, otherAdmin, Roles.Moderation.PROTECTED),
            Arguments.of("admin against themselves", admin, admin, Roles.Moderation.SELF),
            Arguments.of("admin against a member", admin, member, Roles.Moderation.ALLOWED),
            Arguments.of("admin against a visitor", admin, visitor, Roles.Moderation.ALLOWED),
            Arguments.of("owner against an admin", owner, admin, Roles.Moderation.ALLOWED),
            Arguments.of("owner against a member", owner, member, Roles.Moderation.ALLOWED),
            Arguments.of("owner against themselves", owner, owner, Roles.Moderation.SELF),
            Arguments.of("member against a visitor", member, visitor, Roles.Moderation.NOT_MANAGER),
            Arguments.of("member against the owner", member, owner, Roles.Moderation.NOT_MANAGER),
            Arguments.of("visitor against a member", visitor, member, Roles.Moderation.NOT_MANAGER),
            Arguments.of("unknown actor", null, member, Roles.Moderation.NOT_MANAGER)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("moderation")
    void localModerationFollowsWorldRoles(String name, UUID actor, UUID target, Roles.Moderation expected) {
        assertThat(ROSTER.moderation(actor, target)).isEqualTo(expected);
    }

    @Test void anAdminWhoLosesMembershipLosesModerationAndProtection() {
        var afterRemoval = new Roles(owner, Set.of(otherAdmin, member), Set.of(admin, otherAdmin));
        assertThat(afterRemoval.moderation(admin, member)).isEqualTo(Roles.Moderation.NOT_MANAGER);
        assertThat(afterRemoval.moderation(otherAdmin, admin)).isEqualTo(Roles.Moderation.ALLOWED);
    }

    @Test void dashboardLinksMustBeAbsoluteHttpsAndCarryTheEncodedServerId() {
        assertThat(ServerMenus.httpsUrl(" https://nexus.example.com/servers/{id} ", "alpha-1"))
            .contains(URI.create("https://nexus.example.com/servers/alpha-1"));
        assertThat(ServerMenus.httpsUrl("https://nexus.example.com/servers/{id}", "a/b?c"))
            .contains(URI.create("https://nexus.example.com/servers/a%2Fb%3Fc"));
        assertThat(ServerMenus.httpsUrl("https://nexus.example.com/servers", "alpha"))
            .contains(URI.create("https://nexus.example.com/servers"));
        for (String rejected : new String[] {"", "  ", "http://nexus.example.com/servers/{id}", "/servers/{id}",
            "javascript:alert(1)", "https:///servers/{id}", "https://exa mple.com/{id}"}) {
            assertThat(ServerMenus.httpsUrl(rejected, "alpha")).as(rejected).isEmpty();
        }
        assertThat(ServerMenus.httpsUrl(null, "alpha")).isEmpty();
    }

    @Test void noticesFollowSinglePlayerTransitionsAndDisabledTimeout() {
        var notice = new IdleNotice();
        assertThat(notice.shouldWarn(owner, 0)).isFalse();
        assertThat(notice.shouldWarn(owner, 120)).isTrue();
        assertThat(notice.shouldWarn(owner, 120)).isFalse();
        assertThat(notice.shouldWarn(null, 120)).isFalse();
        assertThat(notice.shouldWarn(owner, 30)).isTrue();
        assertThat(notice.shouldWarn(member, 30)).isTrue();
    }

    @Test void previewMatchesPartialUpdateAndMembershipIsIdempotent() {
        var current = Server.newBuilder().setMotd("Before").addMemberUuids(member.toString()).build();
        var change = ServerEdit.by("realm", owner).setVisibility(ServerEdit.visibility("private")).build();
        assertThat(change.getActorUuid()).isEqualTo(owner.toString());
        var next = ServerEdit.preview(current, change);
        assertThat(next.getVisibility()).isEqualTo(Visibility.VISIBILITY_PRIVATE);
        assertThat(next.getMotd()).isEqualTo("Before");
        assertThat(ServerEdit.preview(next, ServerEdit.by("realm", owner).setMotd("").build()).getMotd()).isEmpty();
        var promote = ServerEdit.membership(next, owner, member, Roles.Role.ADMIN);
        assertThat(promote.getAddMemberUuidsList()).isEmpty();
        assertThat(promote.getAddAdminMemberUuidsList()).containsExactly(member.toString());
        var promoted = ServerEdit.preview(next, promote);
        assertThat(promoted.getMemberUuidsList()).containsExactly(member.toString());
        assertThat(promoted.getAdminMemberUuidsList()).containsExactly(member.toString());
        var demote = ServerEdit.membership(promoted, owner, member, Roles.Role.MEMBER);
        assertThat(ServerEdit.preview(promoted, demote).getAdminMemberUuidsList()).isEmpty();
        var removed = ServerEdit.preview(promoted, ServerEdit.membership(promoted, owner, member, Roles.Role.VISITOR));
        assertThat(removed.getMemberUuidsList()).isEmpty();
        assertThat(removed.getAdminMemberUuidsList()).isEmpty();
        assertThatThrownBy(() -> ServerEdit.membership(next, owner, owner, Roles.Role.VISITOR))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerEdit.membership(next, owner, admin, Roles.Role.ADMIN))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
