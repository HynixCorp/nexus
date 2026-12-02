package us.jcedeno.nexus.proxy;

import com.google.protobuf.Duration;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.*;
import static us.jcedeno.nexus.proto.v1.PunishmentKind.*;

final class ModerationCommands {
    private static final Map<String, PunishmentKind> ISSUES = Map.of(
            "ban", PUNISHMENT_KIND_BAN, "tempban", PUNISHMENT_KIND_TEMPBAN,
            "mute", PUNISHMENT_KIND_MUTE, "tempmute", PUNISHMENT_KIND_TEMPMUTE,
            "kick", PUNISHMENT_KIND_KICK, "warn", PUNISHMENT_KIND_WARN);
    private static final List<String> REPORT_STATES = List.of("all", "open", "claimed", "resolved");
    private static final Pattern DURATION = Pattern.compile("([1-9][0-9]{0,8})([smhdw])");
    private static final Pattern SERVER = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}");
    private final NexusProxyPlugin plugin;
    private final ProxyModeration moderation;

    ModerationCommands(NexusProxyPlugin plugin, ProxyModeration moderation) {
        this.plugin = plugin;
        this.moderation = moderation;
    }

    void register() {
        Stream.concat(ISSUES.keySet().stream(), Stream.of("unban", "unmute", "history", "alts", "reports", "sc"))
                .forEach(this::register);
    }

    private void register(String command) {
        var manager = plugin.proxy.getCommandManager();
        var metadata = manager.metaBuilder(command).plugin(plugin).build();
        manager.register(metadata, new SimpleCommand() {
            @Override public boolean hasPermission(Invocation invocation) {
                var source = invocation.source();
                return command.equals("reports")
                        ? Stream.of("view", "claim", "resolve").anyMatch(action -> reportPermission(source, action))
                        : source.hasPermission("nexus.moderation." + (command.equals("sc") ? "staffchat" : command));
            }

            @Override public void execute(Invocation invocation) {
                if (!hasPermission(invocation)) return;
                Thread.startVirtualThread(() -> run(command, invocation.source(), invocation.arguments()));
            }

            @Override public CompletableFuture<List<String>> suggestAsync(Invocation invocation) {
                if (!hasPermission(invocation)) return CompletableFuture.completedFuture(List.of());
                return suggestions(command, invocation.source(), invocation.arguments());
            }
        });
    }

    private void run(String command, CommandSource source, String[] args) {
        try {
            if (!moderation.staffConfigured()) {
                say(source, "moderation-staff-unavailable");
                return;
            }
            String actor = source instanceof Player p ? p.getUniqueId().toString() : "";
            if (command.equals("sc")) {
                String text = String.join(" ", args).strip();
                if (text.isEmpty() || text.getBytes(StandardCharsets.UTF_8).length > 1024) throw new IllegalArgumentException();
                String name = source instanceof Player player ? player.getUsername() : plugin.settings.id();
                var request = SendStaffChatRequest.newBuilder().setSenderName(name).setMessage(text).setActorUuid(actor).build();
                moderation.staffCall("SendStaffChat", request, SendStaffChatResponse.parser(), false).join();
                return;
            }
            if (command.equals("reports")) {
                reports(source, args);
                return;
            }
            if (args.length == 0) throw new IllegalArgumentException();
            var player = target(args[0]);
            if (player.isEmpty()) {
                say(source, "not-found", "target", args[0]);
                return;
            }
            switch (command) {
                case "history" -> history(source, player.get().uuid(), actor, args);
                case "alts" -> alts(source, player.get().uuid(), actor, args);
                case "unban", "unmute" -> revoke(source, player.get(), actor, command, args);
                default -> issue(source, player.get(), actor, ISSUES.get(command), args);
            }
        } catch (IllegalArgumentException invalid) {
            say(source, "usage", "usage", usage(command));
        } catch (RuntimeException failure) {
            Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
            if (cause instanceof NexusRpcException rpc && Set.of("invalid_argument", "not_found", "unauthenticated",
                    "permission_denied", "failed_precondition", "resource_exhausted").contains(rpc.code())) {
                say(source, "rpc-error", "detail", rpc.getMessage());
            } else {
                plugin.log.warn("Moderation command /{} failed", command);
                say(source, "moderation-unavailable");
            }
        }
    }

    private void issue(CommandSource source, Target target, String actor, PunishmentKind kind, String[] args) {
        int offset = 1;
        var request = IssuePunishmentRequest.newBuilder().setPlayerUuid(target.uuid()).setActorUuid(actor).setKind(kind);
        if (kind == PUNISHMENT_KIND_TEMPBAN || kind == PUNISHMENT_KIND_TEMPMUTE) {
            if (args.length <= offset) throw new IllegalArgumentException();
            request.setDuration(Duration.newBuilder().setSeconds(durationSeconds(args[offset++])));
        }
        var details = details(args, offset, true);
        var result = moderation.staffCall("IssuePunishment", request.setServerId(details.server())
                .setReason(details.reason()).setEvidence(details.evidence()).build(), IssuePunishmentResponse.parser(), false).join();
        var p = result.getPunishment();
        source.sendMessage(plugin.messages.forSource(source).get("moderation-issued", Map.of("player", target.about(p.getPlayerUuid()).label()),
                "kind", label(p.getKind()), "id", p.getId()));
    }

    private void revoke(CommandSource source, Target target, String actor, String command, String[] args) {
        var details = details(args, 1, false);
        var request = RevokePunishmentRequest.newBuilder().setPlayerUuid(target.uuid()).setActorUuid(actor)
                .setKind(command.equals("unban") ? PUNISHMENT_KIND_BAN : PUNISHMENT_KIND_MUTE)
                .setServerId(details.server()).setReason(details.reason()).build();
        var result = moderation.staffCall("RevokePunishment", request, RevokePunishmentResponse.parser(), false).join();
        source.sendMessage(plugin.messages.forSource(source).get("moderation-revoked", Map.of("player", target.label()),
                "count", Integer.toString(result.getPunishmentsCount())));
    }

    private void history(CommandSource source, String player, String actor, String[] args) {
        if (args.length > 2) throw new IllegalArgumentException();
        var request = HistoryRequest.newBuilder().setPlayerUuid(player).setActorUuid(actor).setPageSize(10)
                .setPageToken(args.length == 2 ? args[1] : "").build();
        var result = moderation.staffCall("History", request, HistoryResponse.parser(), true).join();
        if (result.getPunishmentsCount() == 0) say(source, "moderation-history-empty");
        result.getPunishmentsList().forEach(p -> {
            String state = p.hasRevokedAt() ? "revoked" : p.hasExpiresAt() && !BanChecks.expires(p).isAfter(Instant.now())
                    ? "expired" : "";
            say(source, "moderation-history-row", "kind", label(p.getKind()), "id", p.getId(), "server",
                    p.getServerId().isEmpty() ? "network" : p.getServerId(), "reason", p.getReason(), "state", state,
                    "at", Instant.ofEpochSecond(p.getIssuedAt().getSeconds()).toString(), "actor", p.getIssuedBy());
            if (!p.getEvidence().isEmpty()) say(source, "moderation-history-evidence", "evidence", p.getEvidence());
            if (p.hasRevokedAt()) say(source, "moderation-history-revocation", "actor", p.getRevokedBy(), "reason", p.getRevokeReason());
        });
        next(source, result.getNextPageToken());
    }

    private void alts(CommandSource source, String player, String actor, String[] args) {
        if (args.length != 1) throw new IllegalArgumentException();
        var result = moderation.staffCall("FindAlts", FindAltsRequest.newBuilder().setPlayerUuid(player)
                .setActorUuid(actor).build(), FindAltsResponse.parser(), true).join();
        if (result.getPlayerUuidsCount() == 0) say(source, "moderation-alts-empty");
        else {
            say(source, "moderation-alts-heading");
            for (String alt : result.getPlayerUuidsList()) say(source, "moderation-alt", "player", alt);
            if (result.getTruncated()) say(source, "moderation-alts-truncated");
        }
    }

    private void reports(CommandSource source, String[] args) {
        String action = args.length == 0 ? "list" : args[0].toLowerCase(Locale.ROOT);
        String actor = source instanceof Player p ? p.getUniqueId().toString() : "";
        switch (action) {
            case "list", "show" -> {
                if (!requireReportPermission(source, "view")) return;
                listReports(source, actor, action, args);
            }
            case "claim" -> {
                if (!requireReportPermission(source, "claim")) return;
                if (args.length != 2) throw new IllegalArgumentException();
                var result = moderation.staffCall("ClaimReport", ClaimReportRequest.newBuilder().setReportId(args[1])
                        .setActorUuid(actor).build(), ClaimReportResponse.parser(), false).join();
                say(source, "moderation-report-claimed", "id", result.getReport().getId());
            }
            case "resolve" -> {
                if (!requireReportPermission(source, "resolve")) return;
                if (args.length < 3) throw new IllegalArgumentException();
                var request = ResolveReportRequest.newBuilder().setReportId(args[1]).setActorUuid(actor)
                        .setResolution(String.join(" ", Arrays.copyOfRange(args, 2, args.length))).build();
                var result = moderation.staffCall("ResolveReport", request, ResolveReportResponse.parser(), false).join();
                say(source, "moderation-report-resolved", "id", result.getReport().getId());
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private void listReports(CommandSource source, String actor, String action, String[] args) {
        boolean show = action.equals("show");
        var request = ListReportsRequest.newBuilder().setPageSize(10).setActorUuid(actor);
        if (show) {
            if (args.length != 2) throw new IllegalArgumentException();
            request.setReportId(args[1]);
        } else {
            if (args.length > 3) throw new IllegalArgumentException();
            String state = args.length < 2 ? "all" : args[1].toLowerCase(Locale.ROOT);
            if (!REPORT_STATES.contains(state)) throw new IllegalArgumentException();
            if (!state.equals("all")) request.setState(ReportState.valueOf("REPORT_STATE_" + state.toUpperCase(Locale.ROOT)));
            if (args.length == 3) request.setPageToken(args[2]);
        }
        var result = moderation.staffCall("ListReports", request.build(), ListReportsResponse.parser(), true).join();
        if (result.getReportsCount() == 0) say(source, "moderation-reports-empty");
        for (Report report : result.getReportsList()) {
            say(source, "moderation-report-row", "id", report.getId(), "target", report.getTargetUuid(), "server", report.getServerId(),
                    "state", report.getState().name().replace("REPORT_STATE_", "").toLowerCase(Locale.ROOT),
                    "category", report.getCategory().name().replace("REPORT_CATEGORY_", "").toLowerCase(Locale.ROOT));
            if (show) {
                say(source, "moderation-report-details", "reporter", report.getReporterUuid(), "message", report.getMessage());
                if (!report.getClaimedBy().isEmpty()) say(source, "moderation-report-owner", "owner", report.getClaimedBy());
                if (!report.getResolution().isEmpty()) say(source, "moderation-report-resolution", "resolution", report.getResolution());
                report.getChatContextList().forEach(line -> say(source, "moderation-report-line", "name", line.getPlayerName(),
                        "message", line.getMessage()));
            }
        }
        next(source, result.getNextPageToken());
    }

    private static boolean reportPermission(CommandSource source, String action) {
        return source.hasPermission("nexus.moderation.reports." + action);
    }

    private boolean requireReportPermission(CommandSource source, String action) {
        boolean allowed = reportPermission(source, action);
        if (!allowed) say(source, "moderation-permission");
        return allowed;
    }

    private CompletableFuture<List<String>> suggestions(String command, CommandSource source, String[] args) {
        if (command.equals("sc")) return CompletableFuture.completedFuture(List.of());
        if (command.equals("reports")) {
            Stream<String> choices = Stream.empty();
            if (args.length <= 1) {
                choices = Stream.of("list", "show", "claim", "resolve")
                        .filter(action -> reportPermission(source, action.equals("list") || action.equals("show") ? "view" : action));
            } else if (args.length == 2 && args[0].equalsIgnoreCase("list") && reportPermission(source, "view")) {
                choices = REPORT_STATES.stream();
            }
            return CompletableFuture.completedFuture(matching(choices, args));
        }
        if (args.length <= 1) {
            return remotePlayers().thenApply(remote -> matching(Stream.concat(plugin.proxy.getAllPlayers().stream().map(Player::getUsername),
                    remote.map(PlayerRef::getName)), args));
        }
        if (args.length == 2 && (command.equals("tempban") || command.equals("tempmute"))) {
            return CompletableFuture.completedFuture(matching(Stream.of("15m", "1h", "1d", "7d"), args));
        }
        if (!command.equals("history") && !command.equals("alts") && args[args.length - 1].startsWith("--")) {
            return CompletableFuture.completedFuture(matching(plugin.proxy.getAllServers().stream()
                    .map(server -> "--server=" + server.getServerInfo().getName()), args));
        }
        return CompletableFuture.completedFuture(List.of());
    }

    private CompletableFuture<Stream<PlayerRef>> remotePlayers() {
        return plugin.events.allServerStatuses().thenApply(statuses -> statuses.stream()
                .flatMap(status -> status.getHeartbeat().getPlayersList().stream()));
    }

    /**
     * The player a staff command acts on: the UUID sent to moderation and, when known, the username shown to staff.
     *
     * @param uuid canonical player UUID
     * @param name username, blank when no source knows it
     */
    record Target(String uuid, String name) {
        Target {
            name = name == null ? "" : name;
        }

        /** This target when the moderation service answered for the same player, otherwise the UUID it returned. */
        Target about(String returned) {
            return returned.isEmpty() || returned.equalsIgnoreCase(uuid) ? this : new Target(returned, "");
        }

        /** The username with the UUID on hover (click copies it), or the UUID alone when the name is unknown. */
        Component label() {
            if (name.isBlank()) return Component.text(uuid);
            return Component.text(name).hoverEvent(HoverEvent.showText(Component.text(uuid)))
                    .clickEvent(ClickEvent.copyToClipboard(uuid));
        }
    }

    /**
     * Resolves a name or UUID argument. Names match an online player on this proxy, then a unique player in the
     * network's heartbeats. A UUID is accepted as it is and its name looked up for the confirmation.
     */
    private Optional<Target> target(String input) {
        var online = plugin.proxy.getPlayer(input);
        if (online.isPresent()) return Optional.of(new Target(online.get().getUniqueId().toString(), online.get().getUsername()));
        Optional<String> id = canonicalUuid(input);
        if (id.isPresent()) return Optional.of(new Target(id.get(), knownName(id.get())));
        // A name may refer to a player on another proxy.
        var matches = remotePlayers().join().filter(p -> p.getName().equalsIgnoreCase(input) && !p.getUuid().isEmpty())
                .map(p -> new Target(p.getUuid(), p.getName())).distinct().limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    /** The UUID's lower-case canonical form, when the input is a complete UUID. */
    static Optional<String> canonicalUuid(String input) {
        try {
            UUID id = UUID.fromString(input);
            return id.toString().equalsIgnoreCase(input) ? Optional.of(id.toString()) : Optional.empty();
        } catch (IllegalArgumentException notUuid) {
            return Optional.empty();
        }
    }

    /**
     * The username for a UUID argument: an online player on this proxy, the network's heartbeats, then the stored
     * profile. Blank when none answers, so the confirmation falls back to the UUID.
     */
    private String knownName(String uuid) {
        var online = plugin.proxy.getPlayer(UUID.fromString(uuid));
        if (online.isPresent()) return online.get().getUsername();
        try {
            var remote = remotePlayers().get(2, TimeUnit.SECONDS)
                    .filter(p -> p.getUuid().equalsIgnoreCase(uuid) && !p.getName().isBlank()).findFirst();
            if (remote.isPresent()) return remote.get().getName();
            return plugin.api == null ? "" : plugin.api.getProfile(uuid).get(2, TimeUnit.SECONDS).getName();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception unavailable) {
            // The name is cosmetic: the command still acts on the UUID.
            return "";
        }
    }

    private static List<String> matching(Stream<String> choices, String[] args) {
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        return choices.filter(option -> !option.isEmpty() && option.toLowerCase(Locale.ROOT).startsWith(prefix))
                .distinct().sorted(String.CASE_INSENSITIVE_ORDER).limit(50).toList();
    }

    static long durationSeconds(String input) {
        var matcher = DURATION.matcher(input.toLowerCase(Locale.ROOT));
        if (!matcher.matches()) throw new IllegalArgumentException();
        long factor = switch (matcher.group(2)) {
            case "s" -> 1;
            case "m" -> 60;
            case "h" -> 3600;
            case "d" -> 86400;
            case "w" -> 604800;
            default -> throw new IllegalArgumentException();
        };
        long seconds = Long.parseLong(matcher.group(1)) * factor;
        if (seconds > 315_360_000) throw new IllegalArgumentException();
        return seconds;
    }

    record Details(String server, String evidence, String reason) {}

    static Details details(String[] args, int offset, boolean allowEvidence) {
        String server = "";
        String evidence = "";
        while (offset < args.length) {
            String flag = args[offset];
            if (flag.equals("--")) {
                offset++;
                break;
            }
            if (flag.startsWith("--server=") && server.isEmpty()) {
                server = flag.substring("--server=".length());
                if (!SERVER.matcher(server).matches()) throw new IllegalArgumentException();
            } else if (allowEvidence && flag.startsWith("--evidence=") && evidence.isEmpty()) {
                evidence = flag.substring("--evidence=".length());
                if (evidence.isBlank()) throw new IllegalArgumentException();
            } else if (flag.startsWith("--")) {
                throw new IllegalArgumentException();
            } else {
                break;
            }
            offset++;
        }
        String reason = String.join(" ", Arrays.copyOfRange(args, offset, args.length)).strip();
        if (reason.isEmpty()) throw new IllegalArgumentException();
        return new Details(server, evidence, reason);
    }

    private static String label(PunishmentKind kind) {
        return kind.name().replace("PUNISHMENT_KIND_", "").toLowerCase(Locale.ROOT);
    }

    private static String usage(String command) {
        return switch (command) {
            case "reports" -> "/reports list [all|open|claimed|resolved] [cursor] | show <id> | claim <id> | resolve <id> <resolution>";
            case "history" -> "/history <name-or-uuid> [cursor]";
            case "alts" -> "/alts <name-or-uuid>";
            case "sc" -> "/sc <message>";
            default -> "/" + command + " <name-or-uuid>"
                    + (command.equals("tempban") || command.equals("tempmute") ? " <duration>" : "")
                    + " [--server=<id>]" + (ISSUES.containsKey(command) ? " [--evidence=<reference>]" : "") + " <reason>";
        };
    }

    private void next(CommandSource source, String cursor) {
        if (!cursor.isEmpty()) say(source, "moderation-next", "cursor", cursor);
    }

    private void say(CommandSource source, String key, String... values) {
        source.sendMessage(plugin.messages.forSource(source).get(key, values));
    }
}
