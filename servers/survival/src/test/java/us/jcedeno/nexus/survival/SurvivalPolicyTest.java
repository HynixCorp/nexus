package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.*;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.Visibility;

class SurvivalPolicyTest {
    private final UUID owner = UUID.randomUUID(), admin = UUID.randomUUID(), member = UUID.randomUUID();

    @Test void ownershipAndMembershipMustPrecedeDelegation() {
        var roles = new Roles(owner, Set.of(admin, member, owner), Set.of(admin, owner));
        assertThat(roles.of(owner)).isEqualTo(Roles.Role.OWNER);
        assertThat(roles.of(admin)).isEqualTo(Roles.Role.ADMIN);
        assertThat(roles.of(member)).isEqualTo(Roles.Role.MEMBER);
        assertThat(new Roles(null, Set.of(), Set.of(admin)).of(admin)).isEqualTo(Roles.Role.VISITOR);
        assertThat(roles.of(null)).isEqualTo(Roles.Role.VISITOR);
    }

    @Test void adminPermissionsAreAnExplicitAllowlist() {
        assertThat(Roles.Role.OWNER.permissions()).isEqualTo(Roles.Role.ADMIN.permissions());
        assertThat(Roles.Role.ADMIN.permissions()).containsExactlyInAnyOrder(
            "minecraft.command.gamemode", "minecraft.command.teleport", "minecraft.command.tp",
            "minecraft.command.time", "minecraft.command.weather", "minecraft.command.kick", "minecraft.command.ban",
            "minecraft.command.banlist", "minecraft.command.pardon", "minecraft.command.whitelist",
            "minecraft.command.gamerule", "minecraft.command.difficulty", "minecraft.command.worldborder");
        assertThat(Roles.Role.MEMBER.permissions()).isEmpty();
        assertThat(Roles.Role.VISITOR.permissions()).isEmpty();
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
        assertThat(ServerEdit.preview(next, ServerEdit.membership("realm", owner, member, false)).getMemberUuidsList())
            .containsExactly(member.toString());
        assertThat(ServerEdit.preview(next, ServerEdit.membership("realm", owner, member, true)).getMemberUuidsList()).isEmpty();
        assertThatThrownBy(() -> ServerEdit.membership("realm", owner, owner, true)).isInstanceOf(IllegalArgumentException.class);
    }
}
