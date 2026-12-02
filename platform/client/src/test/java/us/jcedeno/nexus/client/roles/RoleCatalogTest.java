package us.jcedeno.nexus.client.roles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RoleCatalogTest {
    private static final List<String> HELPER_NODES = List.of(
        "nexus.moderation.warn", "nexus.moderation.kick", "nexus.moderation.tempmute",
        "nexus.moderation.reports.view", "nexus.moderation.reports.claim", "nexus.moderation.reports.notify",
        "nexus.moderation.staffchat");
    private static final List<String> BAN_NODES = List.of(
        "nexus.moderation.ban", "nexus.moderation.tempban", "nexus.moderation.unban", "nexus.moderation.mute",
        "nexus.moderation.unmute", "nexus.moderation.history", "nexus.moderation.alts", "nexus.moderation.reports.resolve");

    @Test void canonicalCatalogListsTheRolesInDisplayOrderWithRanks() {
        var catalog = RoleCatalog.defaults();

        assertThat(catalog.roles()).extracting(RoleDefinition::id)
            .containsExactly("owner", "admin", "senior_moderator", "moderator", "helper", "media", "host", "builder");
        assertThat(catalog.roles()).extracting(RoleDefinition::rank).containsExactly(50, 40, 30, 20, 10, 0, 0, 0);
        assertThat(catalog.roles()).allSatisfy(role -> assertThat(role.prefix()).isNotBlank());
        assertThat(catalog.role("owner").orElseThrow().grants()).contains("admin");
        assertThat(catalog.role("senior_moderator").orElseThrow().grants()).containsExactly("helper");
    }

    @Test void inheritanceBuildsEachStaffBundleWithoutRepeatingNodes() {
        var catalog = RoleCatalog.defaults();
        var helper = catalog.role("helper").orElseThrow().permissions();
        var moderator = catalog.role("moderator").orElseThrow().permissions();
        var senior = catalog.role("senior_moderator").orElseThrow().permissions();
        var admin = catalog.role("admin").orElseThrow().permissions();
        var owner = catalog.role("owner").orElseThrow().permissions();

        assertThat(helper).containsExactlyInAnyOrderElementsOf(HELPER_NODES);
        assertThat(helper).doesNotContainAnyElementsOf(BAN_NODES);
        assertThat(moderator).containsAll(HELPER_NODES).containsAll(BAN_NODES).contains("nexus.uhc.moderate", "nexus.proxy.find");
        assertThat(senior).isEqualTo(moderator);
        assertThat(admin).containsAll(moderator)
            .contains("nexus.uhc.host", "nexus.lobby.build", "nexus.lobby.admin", "nexus.proxy.admin", "nexus.proxy.alert", "nexus.proxy.send");
        assertThat(owner).isEqualTo(admin);
        assertThat(catalog.role("media").orElseThrow().permissions()).isEmpty();
        assertThat(catalog.role("host").orElseThrow().permissions())
            .containsExactlyInAnyOrder("nexus.uhc.host", "nexus.hungergames.host", "nexus.skywars.host",
                "nexus.arcade.host", "nexus.bedwars.host", "nexus.bridge.host", "nexus.buildbattle.host", "nexus.duels.host", "nexus.murdermystery.host", "nexus.tntgames.host");
        assertThat(catalog.role("host").orElseThrow().permissions()).doesNotContain("nexus.moderation.kick");
    }

    @Test void heldRolesCombineIntoOneBundleAndPickTheHighestDisplayRole() {
        var catalog = RoleCatalog.defaults();

        assertThat(catalog.permissions(List.of("host", "builder", "unknown")))
            .containsExactly(
                "nexus.arcade.host", "nexus.bedwars.host", "nexus.bridge.host", "nexus.buildbattle.host", "nexus.duels.host", "nexus.hungergames.host", "nexus.lobby.build", "nexus.murdermystery.host", "nexus.skywars.host", "nexus.tntgames.host", "nexus.uhc.host");
        assertThat(catalog.permissions(List.of())).isEmpty();
        assertThat(catalog.display(List.of("host", "moderator", "media"))).map(RoleDefinition::id).contains("moderator");
        assertThat(catalog.display(List.of("host", "media"))).map(RoleDefinition::id).contains("media");
        assertThat(catalog.display(List.of())).isEmpty();
        assertThat(catalog.rank(List.of("host", "helper"))).isEqualTo(10);
        assertThat(catalog.rank(List.of("media"))).isZero();
        assertThat(catalog.order(List.of("builder", "x", "admin", "builder"))).containsExactly("admin", "builder");
    }

    @Test void overrideRenamesAndAdjustsNodesButKeepsEnforcedFields(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(RoleCatalog.OVERRIDE_FILE);
        Files.writeString(file, """
            {
              // Comments are allowed in a server override.
              "roles": [
                {"id": "builder", "name": "Architect", "prefix": "<green>ARCH</green> ", "permissions": ["worldedit.wand"]},
                {"id": "moderator", "rank": 99, "grants": ["admin"], "permissions": ["-nexus.uhc.moderate", "nexus.extra.tool"]},
                {"id": "superstar", "permissions": ["anything"]}
              ]
            }
            """);
        List<String> warnings = new ArrayList<>();

        var catalog = RoleCatalog.load(file, warnings::add);

        var builder = catalog.role("builder").orElseThrow();
        assertThat(builder.name()).isEqualTo("Architect");
        assertThat(builder.prefix()).isEqualTo("<green>ARCH</green> ");
        assertThat(builder.permissions()).containsExactlyInAnyOrder("nexus.lobby.build", "worldedit.wand");
        var moderator = catalog.role("moderator").orElseThrow();
        assertThat(moderator.rank()).isEqualTo(20);
        assertThat(moderator.grants()).isEmpty();
        assertThat(moderator.permissions()).contains("nexus.extra.tool").doesNotContain("nexus.uhc.moderate");
        assertThat(catalog.role("senior_moderator").orElseThrow().permissions())
            .as("a removed node also leaves inheriting roles").doesNotContain("nexus.uhc.moderate").contains("nexus.extra.tool");
        assertThat(catalog.role("superstar")).isEmpty();
        assertThat(warnings).hasSize(2).anySatisfy(w -> assertThat(w).contains("superstar"))
            .anySatisfy(w -> assertThat(w).contains("moderator"));
    }

    @Test void missingOverrideFileUsesTheDefaults(@TempDir Path dir) throws Exception {
        assertThat(RoleCatalog.load(dir.resolve("absent.json"), w -> { }).roles())
            .isEqualTo(RoleCatalog.defaults().roles());
    }

    @Test void malformedDocumentsAreRejected() {
        assertThatThrownBy(() -> RoleCatalog.parse(new StringReader(catalog("""
            {"id": "a", "name": "A", "rank": 10, "inherits": ["b"]}, {"id": "b", "name": "B", "rank": 5, "inherits": ["a"]}
            """)), null, w -> { })).hasMessageContaining("cycle");
        assertThatThrownBy(() -> RoleCatalog.parse(new StringReader(catalog("""
            {"id": "a", "name": "A", "rank": 10, "grants": ["b"]}, {"id": "b", "name": "B", "rank": 10}
            """)), null, w -> { })).hasMessageContaining("equal or higher rank");
        assertThatThrownBy(() -> RoleCatalog.parse(new StringReader(catalog("""
            {"id": "a", "name": "A", "inherits": ["missing"]}
            """)), null, w -> { })).hasMessageContaining("unknown role");
        assertThatThrownBy(() -> RoleCatalog.parse(new StringReader(catalog("""
            {"id": "a", "name": "A"}, {"id": "a", "name": "Again"}
            """)), null, w -> { })).hasMessageContaining("duplicate");
        assertThatThrownBy(() -> RoleCatalog.parse(new StringReader(catalog("""
            {"id": "Bad Id", "name": "A"}
            """)), null, w -> { })).hasMessageContaining("role IDs");
        assertThatThrownBy(() -> RoleCatalog.parse(new StringReader(catalog("""
            {"id": "a", "name": "A", "permissions": ["has space"]}
            """)), null, w -> { })).hasMessageContaining("invalid permission node");
        assertThatThrownBy(() -> RoleCatalog.parse(new StringReader(catalog("{\"id\": \"a\", \"name\": \"A\"}")),
            new StringReader("{ not json"), w -> { })).hasMessageContaining("malformed role override");
    }

    private static String catalog(String roles) {
        return "{\"schema\": 1, \"roles\": [" + roles + "]}";
    }
}
