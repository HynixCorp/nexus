package us.jcedeno.nexus.survival;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.StopServerRequest;
import us.jcedeno.nexus.proto.v1.UpdateServerRequest;

/** Main-thread directory cache. Only confirmed records feed the permission and whitelist snapshots. */
final class ServerDirectory {
    private final SurvivalPlugin plugin;
    private final Set<UUID> admins;
    private volatile Server confirmed;
    private Server preview;
    private long revision;
    private boolean reading;
    private boolean stopping;
    private volatile Roles roles;
    private String plan;
    private UUID planOwner;

    ServerDirectory(SurvivalPlugin plugin) {
        this.plugin = plugin;
        var config = plugin.getConfig();
        var context = plugin.api.context();
        admins = ids(config.getStringList("roles.admins"));
        var members = ids(config.getStringList("roles.members"));
        members.addAll(admins);
        confirmed = Server.newBuilder().setId(context.serverId())
            .setSlug(context.setting("slug").orElse(config.getString("slug", "")))
            .setDisplayName(context.displayName()).setMotd(config.getString("directory.motd", ""))
            .setVisibility(ServerEdit.visibility(config.getString("directory.visibility", "unlisted")))
            .addAllMemberUuids(members.stream().map(UUID::toString).toList()).build();
        plan = config.getString("plan", "");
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
    String plan() { return plan; }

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
        return plugin.api.context().ownerUuid().orElseGet(() -> plugin.api.standalone()
            ? System.getProperty("nexus.owner", plugin.getConfig().getString("roles.dev-owner", ""))
            : confirmed.getOwnerUuid());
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
        roles = new Roles(owner, ids(confirmed.getMemberUuidsList()), admins);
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
            if (started != revision || failure != null || !record.getId().equals(confirmed.getId())) return;
            accept(record);
            UUID owner = roles.owner();
            if (owner != null && !owner.equals(planOwner)) {
                planOwner = owner;
                Schedulers.onMain(plugin, call(() -> plugin.api.controlPlane().getProfile(owner.toString())), (profile, error) -> {
                    if (!owner.equals(planOwner)) return;
                    if (error == null) plan = profile.getPlan();
                    else planOwner = null;
                });
            }
        });
    }

    private void accept(Server record) {
        confirmed = record;
        admins.retainAll(ids(record.getMemberUuidsList()));
        var config = plugin.getConfig();
        boolean changed = storeList("roles.members", record.getMemberUuidsList())
            | storeList("roles.admins", admins.stream().map(UUID::toString).toList());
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

    private boolean storeList(String key, List<String> values) {
        var sorted = values.stream().sorted().toList();
        if (plugin.getConfig().getStringList(key).equals(sorted)) return false;
        plugin.getConfig().set(key, sorted);
        return true;
    }

    void edit(Player actor, UpdateServerRequest change, UUID target, String name, boolean grantAdmin) {
        if (!plugin.owner(actor) || !actor.getUniqueId().toString().equals(change.getActorUuid())) return;
        if (preview != null) { plugin.notice(actor, "busy"); return; }
        if (target != null && confirmed.getMemberUuidsList().contains(target.toString()) && change.getRemoveMemberUuidsCount() == 0) {
            setAdmin(target, grantAdmin);
            accept(confirmed);
            if (name != null) rememberMember(target, name);
            plugin.notice(actor, "saved");
            return;
        }
        revision++;
        preview = ServerEdit.preview(confirmed, change);
        plugin.notice(actor, "saving");
        CompletableFuture<Server> write = plugin.api.standalone() ? CompletableFuture.completedFuture(preview)
            : call(() -> plugin.api.controlPlane().updateServer(change));
        Schedulers.onMain(plugin, write, (record, failure) -> {
            preview = null;
            if (failure != null || !record.getId().equals(confirmed.getId())) {
                plugin.notice(actor, "rpc-error");
                refresh();
                return;
            }
            if (target != null) setAdmin(target, grantAdmin);
            accept(record);
            if (target != null && name != null) rememberMember(target, name);
            plugin.notice(actor, "saved");
        });
    }

    private void setAdmin(UUID target, boolean grantAdmin) {
        if (grantAdmin) admins.add(target);
        else admins.remove(target);
    }

    void sleep(Player actor) {
        if (!plugin.owner(actor) || plugin.api.standalone()) return;
        if (stopping) { plugin.notice(actor, "busy"); return; }
        stopping = true;
        var request = StopServerRequest.newBuilder().setId(confirmed.getId()).setActorUuid(actor.getUniqueId().toString())
            .setReason("Owner requested hibernation in game").build();
        Schedulers.onMain(plugin, call(() -> plugin.api.controlPlane().stopServer(request)), (server, failure) -> {
            stopping = false;
            plugin.notice(actor, failure == null ? "sleeping" : "rpc-error");
        });
    }
}
