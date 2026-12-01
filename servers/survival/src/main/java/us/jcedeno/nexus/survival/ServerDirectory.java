package us.jcedeno.nexus.survival;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.StopServerRequest;
import us.jcedeno.nexus.proto.v1.UpdateServerRequest;

/**
 * Main-thread directory cache. Only confirmed records feed the permission and whitelist snapshots.
 * On a managed world the roster is read-only: members and admins change through a player-bound
 * session in the lobby or on the web dashboard, never with this world's own credential.
 */
final class ServerDirectory {
    private final SurvivalPlugin plugin;
    private final Set<UUID> legacyAdmins;
    private volatile Server confirmed;
    private Server preview;
    private long revision;
    private boolean reading;
    private boolean stopping;
    private boolean legacyReported;
    private volatile Roles roles;

    ServerDirectory(SurvivalPlugin plugin) {
        this.plugin = plugin;
        var config = plugin.getConfig();
        var context = plugin.api.context();
        var savedAdmins = ids(config.getStringList("roles.admins"));
        legacyAdmins = plugin.api.standalone() ? new HashSet<>() : savedAdmins;
        var members = ids(config.getStringList("roles.members"));
        var initial = Server.newBuilder().setId(context.serverId())
            .setSlug(context.setting("slug").orElse(config.getString("slug", "")))
            .setDisplayName(context.displayName()).setMotd(config.getString("directory.motd", ""))
            .setVisibility(ServerEdit.visibility(config.getString("directory.visibility", "unlisted")));
        if (plugin.api.standalone()) {
            members.addAll(savedAdmins);
            initial.addAllAdminMemberUuids(savedAdmins.stream().map(UUID::toString).toList());
        }
        confirmed = initial.addAllMemberUuids(members.stream().map(UUID::toString).toList()).build();
        refreshRoles();
    }

    private static Set<UUID> ids(List<String> strings) {
        var result = new HashSet<UUID>();
        for (String value : strings) {
            try { result.add(UUID.fromString(value)); }
            catch (IllegalArgumentException ignored) { /* A malformed UUID grants no access. */ }
        }
        return result;
    }

    Roles roles() { return roles; }
    Server confirmed() { return confirmed; }
    Server display() { return preview == null ? confirmed : preview; }

    String plan() {
        String projected = confirmed.getSettingsOrDefault("plan", "");
        if (!projected.isBlank()) return projected;
        return plugin.api.context().setting("plan").filter(value -> !value.isBlank()).orElseGet(() ->
            plugin.api.standalone() ? plugin.getConfig().getString("plan", "") : "");
    }

    String hostname() {
        Server server = display();
        String dedicated = server.getSlug() + "." + plugin.getConfig().getString("play-domain");
        for (String hostname : server.getHostnamesList()) {
            if (hostname.equalsIgnoreCase(dedicated) || hostname.startsWith(server.getSlug() + ".play.")) return hostname;
        }
        if (!server.getHostnamesList().isEmpty()) return server.getHostnames(0);
        if (!server.getSlug().isBlank()) return dedicated;
        return plugin.api.standalone() ? "localhost" : "";
    }

    private String ownerId() {
        if (!confirmed.getOwnerUuid().isBlank()) return confirmed.getOwnerUuid();
        return plugin.api.context().ownerUuid().orElseGet(() -> plugin.api.standalone()
            ? System.getProperty("nexus.owner", plugin.getConfig().getString("roles.dev-owner", ""))
            : "");
    }

    void join(Player player) {
        if (plugin.api.standalone() && ownerId().isBlank()) {
            plugin.getConfig().set("roles.dev-owner", player.getUniqueId().toString());
            plugin.persist();
        }
        rememberMember(player.getUniqueId(), player.getName());
        refreshRoles();
    }

    void rememberMember(UUID id, String name) {
        String path = "member-names." + id;
        if (confirmed.getMemberUuidsList().contains(id.toString()) && !name.equals(plugin.getConfig().getString(path))) {
            plugin.getConfig().set(path, name);
            plugin.persist();
        }
    }

    String memberName(UUID id) {
        var online = plugin.getServer().getPlayer(id);
        return online == null ? plugin.getConfig().getString("member-names." + id) : online.getName();
    }

    private void refreshRoles() {
        UUID owner = null;
        try { owner = UUID.fromString(ownerId()); }
        catch (IllegalArgumentException ignored) { /* Never elect an owner on a managed server. */ }
        roles = new Roles(owner, ids(confirmed.getMemberUuidsList()), ids(confirmed.getAdminMemberUuidsList()));
        plugin.moderation.pardonOwner(owner);
        plugin.refreshAttachments();
    }

    private static <T> CompletableFuture<T> call(Supplier<CompletableFuture<T>> operation) {
        try { return operation.get(); }
        catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    void refresh() {
        refreshRoles();
        if (plugin.api.standalone() || reading || preview != null) return;
        reading = true;
        long started = revision;
        Schedulers.onMain(plugin, call(() -> plugin.api.controlPlane().getServer(confirmed.getId())), (record, failure) -> {
            reading = false;
            if (started != revision || failure != null || !sameServer(record)) return;
            accept(record);
            reconcileLegacyAdmins(record);
        });
    }

    private void accept(Server record) {
        confirmed = record;
        var config = plugin.getConfig();
        boolean changed = storeList("roles.members", record.getMemberUuidsList());
        if (plugin.api.standalone()) changed |= storeList("roles.admins", record.getAdminMemberUuidsList());
        String visibility = record.getVisibility().name().replace("VISIBILITY_", "").toLowerCase(java.util.Locale.ROOT);
        if (Set.of("public", "private", "unlisted").contains(visibility) && !visibility.equals(config.getString("directory.visibility"))) {
            config.set("directory.visibility", visibility);
            changed = true;
        }
        if (!record.getMotd().equals(config.getString("directory.motd"))) {
            config.set("directory.motd", record.getMotd());
            changed = true;
        }
        if (changed) plugin.persist();
        refreshRoles();
    }

    /**
     * Drops legacy {@code roles.admins} entries that the directory now confirms as admins or that are
     * no longer members. The rest never grant access here. They stay on disk until the owner promotes
     * them through a player-bound session, and the server says so once per start.
     */
    private void reconcileLegacyAdmins(Server record) {
        if (legacyAdmins.isEmpty()) return;
        var members = ids(record.getMemberUuidsList());
        var admins = ids(record.getAdminMemberUuidsList());
        if (legacyAdmins.removeIf(id -> !members.contains(id) || admins.contains(id))) {
            storeList("roles.admins", legacyAdmins.stream().map(UUID::toString).toList());
            plugin.persist();
        }
        if (!legacyAdmins.isEmpty() && !legacyReported) {
            legacyReported = true;
            plugin.getLogger().warning(legacyAdmins.size() + " legacy admin(s) in roles.admins have member access only. "
                + "The owner can promote them from My Servers in the lobby or on the web dashboard. "
                + "Pending UUIDs remain in roles.admins.");
        }
    }

    /** Legacy admins that are still waiting for the owner to promote them. */
    int pendingLegacyAdmins() { return legacyAdmins.size(); }

    private boolean storeList(String key, List<String> values) {
        var sorted = values.stream().sorted().toList();
        if (plugin.getConfig().getStringList(key).equals(sorted)) return false;
        plugin.getConfig().set(key, sorted);
        return true;
    }

    /**
     * Applies a directory edit. Owners and admins may change the MOTD and visibility. Members and
     * admins can only be edited on a standalone world, where the roster is local.
     */
    void edit(Player actor, UpdateServerRequest change, UUID target, String name) {
        boolean roster = ServerEdit.changesMembership(change);
        if (!actor.getUniqueId().toString().equals(change.getActorUuid())
            || !(roster ? plugin.owner(actor) : plugin.admin(actor))) return;
        if (roster && !plugin.api.standalone()) { plugin.notice(actor, "roster-elsewhere"); return; }
        if (preview != null) { plugin.notice(actor, "busy"); return; }
        revision++;
        preview = ServerEdit.preview(confirmed, change);
        plugin.notice(actor, "saving");
        CompletableFuture<Server> write = plugin.api.standalone() ? CompletableFuture.completedFuture(preview)
            : call(() -> plugin.api.controlPlane().updateServer(change));
        Schedulers.onMain(plugin, write, (record, failure) -> {
            preview = null;
            if (failure != null || !sameServer(record)) {
                plugin.notice(actor, rpcMessage(rpcCode(failure)));
                refresh();
                return;
            }
            accept(record);
            reconcileLegacyAdmins(record);
            if (target != null && name != null) rememberMember(target, name);
            plugin.notice(actor, "saved");
        });
    }

    private boolean sameServer(Server record) {
        return record != null && record.getId().equals(confirmed.getId());
    }

    void sleep(Player actor) {
        if (!plugin.admin(actor) || plugin.api.standalone()) return;
        if (stopping) { plugin.notice(actor, "busy"); return; }
        stopping = true;
        var request = StopServerRequest.newBuilder().setId(confirmed.getId()).setActorUuid(actor.getUniqueId().toString())
            .setReason("Manager requested hibernation in game").build();
        Schedulers.onMain(plugin, call(() -> plugin.api.controlPlane().stopServer(request)), (server, failure) -> {
            stopping = false;
            plugin.notice(actor, failure == null && sameServer(server) ? "sleeping" : rpcMessage(rpcCode(failure)));
        });
    }

    private static String rpcCode(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure instanceof NexusRpcException rpc ? rpc.code() : "";
    }

    private static String rpcMessage(String code) {
        return switch (code) {
            case "unimplemented" -> "rpc-unimplemented";
            case "permission_denied" -> "rpc-permission";
            default -> "rpc-error";
        };
    }
}
