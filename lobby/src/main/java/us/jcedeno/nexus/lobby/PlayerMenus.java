package us.jcedeno.nexus.lobby;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.proto.v1.*;

/** Personal statistics, ranked results, plan details and party controls. */
final class PlayerMenus {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;

    PlayerMenus(LobbyPlugin plugin) {
        this.plugin = plugin;
        ui = plugin.ui;
    }

    void profile(Player player) {
        plugin.players.refreshProfile(player);
        plugin.progression.refreshProfile(player);
        ui.open(player, ui.screen(player, "profile", null, screen -> {
            var session = plugin.players.session(player);
            PlayerProfile profile = session.profile;
            if (profile == null) screen.tile("profile", 4, Material.CLOCK, ui.text(player, "nav.loading"), List.of(), null);
            else screen.tile("profile", 4, Material.PLAYER_HEAD, ui.text(player, "profile.name", "player", player.getName()),
                profileLore(player, session), null);
            int index = 0;
            for (LobbyUi.Game game : ui.games().stream().limit(LobbyUi.GRID.size()).toList()) {
                int slot = ui.games().size() <= 7 ? 19 + index : LobbyUi.GRID.get(index);
                List<Component> lore = new ArrayList<>();
                if (session.progression != null) session.progression.getRanksList().stream()
                    .filter(rank -> rank.getGameType().equals(game.id())).forEach(rank -> lore.add(ui.text(player,
                        rank.getDivision().isBlank() ? "progress.placement" : "progress.rank",
                        "mode", LobbyUi.label(rank.getMode()), "rank", rank.getDivision(), "rating", Integer.toString(rank.getRating()),
                        "matches", Integer.toString(rank.getMatches()), "target", Integer.toString(rank.getPlacementMatches()))));
                lore.add(ui.text(player, "profile.stats"));
                screen.tile("game-" + game.id(), slot, game.icon(), ui.text(player, "game.name", "game", game.name()),
                    lore, () -> stats(player, game, 0));
                index++;
            }
            screen.tile("language", 8, Material.WRITABLE_BOOK, plugin.api.messages().translate(player, "language.title"),
                List.of(), () -> { player.closeInventory(); player.performCommand("language"); });
            screen.action("store", 46, Material.EMERALD, "profile.store", () -> plugin.store.home(player));
            screen.action("quests", 47, Material.MAP, "profile.quests",
                () -> plugin.progression.quests(player, ProgressionPeriod.PROGRESSION_PERIOD_DAILY, 0));
            screen.action("pass", 48, Material.WRITABLE_BOOK, "profile.pass", () -> plugin.progression.pass(player, 0));
            screen.action("plan", 49, Material.NETHER_STAR, "profile.plan", () -> plans(player));
            screen.action("daily", 50, Material.SUNFLOWER, "profile.daily", () -> plugin.rewards.open(player));
            screen.action("social", 51, Material.BOOK, "profile.social", () -> plugin.social.home(player));
            screen.action("parkour", 52, Material.IRON_BOOTS, "profile.parkour", () -> plugin.parkour.start(player));
        }));
    }

    void plans(Player player) {
        ui.open(player, ui.screen(player, "plan", () -> profile(player), screen -> {
            PlayerProfile profile = plugin.players.session(player).profile;
            if (profile != null) screen.tile("current", 13, Material.PAPER, ui.text(player, "profile.current"), planLore(player, profile), null);
            var plans = plugin.getConfig().getConfigurationSection("plans.tiers");
            if (plans != null) {
                int index = 0;
                for (String tier : plans.getKeys(false).stream().limit(7).toList()) {
                    String title = plans.getString(tier + ".name", LobbyUi.label(tier));
                    List<Component> lore = plans.getStringList(tier + ".details").stream().map(plugin.api.messages()::parse).toList();
                    screen.tile("tier-" + tier, 19 + index++, Material.NETHER_STAR, ui.text(player, "profile.tier", "tier", title), lore, null);
                }
            }
            PlanPause.upgradeLink(plugin.getConfig().getString("plans.upgrade-url", "")).ifPresent(url ->
                screen.action("upgrade", 49, Material.EMERALD, "profile.upgrade", () -> player.sendMessage(
                    ui.text(player, "profile.open-plans").clickEvent(ClickEvent.openUrl(url)))));
        }));
    }

    private void stats(Player player, LobbyUi.Game game, int page) {
        Runnable back = () -> profile(player);
        String id = LobbyPlayers.id(player);
        var session = plugin.players.session(player);
        var stats = session.progression == null ? null : session.progression.getGamesList().stream()
            .filter(entry -> entry.getGameType().equals(game.id())).findFirst().orElse(null);
        if (stats != null) {
            ui.open(player, ui.screen(player, "stats", back, screen -> renderStats(screen, game, page, stats.getLifetimeMap(),
                stats.getSeasonMap())));
            return;
        }
        ui.load(player, "stats", back, () -> session.progression == null
            ? plugin.backend.rpc().getStats(id, game.id()) : java.util.concurrent.CompletableFuture.completedFuture(PlayerStats.getDefaultInstance()),
            (screen, response) -> {
                var lifetime = new LinkedHashMap<String, Long>();
                response.getStatsList().forEach(entry -> lifetime.put(entry.getKey(), entry.getValue()));
                renderStats(screen, game, page, lifetime, java.util.Map.of());
            });
    }

    private void renderStats(LobbyUi.Screen screen, LobbyUi.Game game, int page, java.util.Map<String, Long> lifetime,
                             java.util.Map<String, Long> season) {
        Player player = screen.player;
        var keys = new java.util.TreeSet<>(lifetime.keySet());
        keys.addAll(season.keySet());
        var entries = DirectoryQuery.slice(List.copyOf(keys), page, LobbyUi.GRID.size());
        if (entries.isEmpty()) screen.notice(Material.PAPER, "stats.empty");
        for (int i = 0; i < entries.size(); i++) {
            String key = entries.get(i);
            screen.put(LobbyUi.GRID.get(i), "stat", Material.PAPER, ui.text(player, "stats.value",
                "stat", LobbyUi.label(key), "value", Long.toString(lifetime.getOrDefault(key, 0L))),
                season.containsKey(key) ? List.of(ui.text(player, "progress.season-value", "value", Long.toString(season.get(key)))) : List.of(), null);
        }
        screen.action("leaderboard", 53, Material.GOLD_INGOT, "stats.leaderboard", () ->
            leaderboard(player, game, () -> stats(player, game, page), 0));
        screen.pager(page + 1, page > 0 ? () -> stats(player, game, page - 1) : null,
            (page + 1) * LobbyUi.GRID.size() < keys.size() ? () -> stats(player, game, page + 1) : null);
    }

    private void leaderboard(Player player, LobbyUi.Game game, Runnable back, int page) {
        int limit = Math.clamp(plugin.getConfig().getInt("leaderboard-menu-entries", 50), 1, 100);
        var request = GetProgressionLeaderboardRequest.newBuilder().setGameType(game.id()).setStatKey(game.leaderboardStat())
            .setMetric(ProgressionMetric.PROGRESSION_METRIC_STAT).setPeriod(ProgressionPeriod.PROGRESSION_PERIOD_ALL_TIME)
            .setLimit(limit).build();
        ui.load(player, "leaderboard", back, () -> plugin.progression.leaderboard(request), (screen, response) -> {
            screen.tile("ranking", 4, Material.GOLD_INGOT, ui.text(player, "stats.ranking", "game", game.name(),
                "stat", LobbyUi.label(game.leaderboardStat())), List.of(), null);
            var entries = DirectoryQuery.slice(response.getEntriesList(), page, LobbyUi.GRID.size());
            if (entries.isEmpty()) screen.notice(Material.PAPER, "stats.leaderboard-empty");
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                PlayerRef reference = entry.getPlayer();
                String name = reference.getName().isBlank() ? plugin.identity.display(reference.getUuid(), "?") : reference.getName();
                screen.put(LobbyUi.GRID.get(i), "rank", Material.GOLD_NUGGET, ui.text(player, "stats.rank",
                    "rank", Long.toString(entry.getRank()), "player", name, "value", Long.toString(entry.getValue())), List.of(), null);
            }
            screen.pager(page + 1, page > 0 ? () -> leaderboard(player, game, back, page - 1) : null,
                (page + 1) * LobbyUi.GRID.size() < response.getEntriesCount() ? () -> leaderboard(player, game, back, page + 1) : null);
        });
    }

    void party(Player player, int page) {
        ui.load(player, "party", null, () -> plugin.backend.rpc().getParty(LobbyPlayers.id(player)), (screen, party) -> {
            if (party.getId().isEmpty()) {
                screen.notice(Material.PLAYER_HEAD, "party.empty");
                screen.action("invite", 48, Material.LIME_DYE, "party.invite", () -> invite(player));
                screen.action("accept", 50, Material.PAPER, "party.accept", () -> accept(player));
                return;
            }
            String leader = party.getLeader().getUuid();
            boolean isLeader = leader.equals(LobbyPlayers.id(player));
            var roster = new LinkedHashMap<String, PlayerRef>();
            if (!leader.isBlank()) roster.put(leader, party.getLeader());
            party.getMembersList().forEach(member -> roster.putIfAbsent(member.getUuid(), member));
            var entries = DirectoryQuery.slice(new ArrayList<>(roster.values()), page, LobbyUi.GRID.size());
            for (int i = 0; i < entries.size(); i++) {
                PlayerRef member = entries.get(i);
                String name = member.getName().isBlank() ? plugin.identity.display(member.getUuid(), "?") : member.getName();
                screen.put(LobbyUi.GRID.get(i), "member", Material.PLAYER_HEAD,
                    ui.text(player, member.getUuid().equals(leader) ? "party.leader" : "party.member", "name", name), List.of(), null);
            }
            if (isLeader) screen.action("invite", 46, Material.LIME_DYE, "party.invite", () -> invite(player));
            screen.action("reload", 52, Material.SUNFLOWER, "party.refresh", () -> party(player, page));
            screen.action("leave", 53, Material.RED_DYE, "party.leave", () ->
                plugin.mutate(player, () -> plugin.backend.rpc().leaveParty(LobbyPlayers.id(player)), ignored -> {
                    ui.say(player, "party.left");
                    if (screen.active()) party(player, 0);
                }, error -> plugin.error(player, error)));
            screen.pager(page + 1, page > 0 ? () -> party(player, page - 1) : null,
                (page + 1) * LobbyUi.GRID.size() < roster.size() ? () -> party(player, page + 1) : null);
        });
    }

    void accept(Player player, String partyId) {
        if (!partyId.matches("[A-Za-z0-9_-]{1,80}")) {
            ui.say(player, "party.bad-code");
            return;
        }
        plugin.mutate(player, () -> plugin.backend.rpc().acceptPartyInvite(AcceptPartyInviteRequest.newBuilder()
            .setPlayerUuid(LobbyPlayers.id(player)).setPartyId(partyId).build()), result -> {
                ui.say(player, "party.joined");
                party(player, 0);
            }, error -> plugin.error(player, error));
    }

    private void accept(Player player) {
        ui.textDialog(player, "party.code", "", 80, code -> accept(player, code.strip()), () -> party(player, 0));
    }

    private void invite(Player player) {
        ui.textDialog(player, "party.target", "", 16, name -> {
            LobbyUi.Screen working = ui.screen(player, "party", () -> party(player, 0),
                screen -> screen.notice(Material.CLOCK, "nav.working"));
            ui.open(player, working);
            plugin.receive(player, plugin.identity.lookup(name), result -> {
                if (!working.active()) return;
                if (result.isEmpty() || result.get().getUuid().equals(LobbyPlayers.id(player))) {
                    ui.say(player, result.isEmpty() ? "player.unknown" : "party.self", "player", name);
                    party(player, 0);
                    return;
                }
                PlayerRef invitee = result.get();
                if (!plugin.mutate(player, () -> plugin.backend.rpc().inviteToParty(InviteToPartyRequest.newBuilder()
                    .setLeaderUuid(LobbyPlayers.id(player)).setInvitee(invitee).build()), party -> {
                        ui.say(player, "party.invited", "player", invitee.getName());
                        tellInvitee(player, party, invitee);
                        if (working.active()) party(player, 0);
                    }, error -> {
                        plugin.error(player, error);
                        if (working.active()) party(player, 0);
                    })) party(player, 0);
            }, error -> {
                plugin.error(player, error);
                if (working.active()) party(player, 0);
            });
        }, () -> party(player, 0));
    }

    private void tellInvitee(Player leader, Party party, PlayerRef invitee) {
        // Velocity delivers production invites from the control plane's party event.
        if (!plugin.backend.standalone()) return;
        String code = party.getId();
        if (!code.matches("[A-Za-z0-9_-]{1,80}")) return;
        Player local = LobbyPlayers.online(invitee.getUuid());
        if (local != null) {
            local.sendMessage(ui.text(local, "party.invitation", "player", leader.getName(), "code", code)
                .clickEvent(ClickEvent.runCommand("/lobby party accept " + code)));
        }
    }

    private List<Component> profileLore(Player player, LobbyPlayers.Session session) {
        var lines = new ArrayList<>(planLore(player, session.profile));
        if (session.progression != null && session.progression.hasLevel()) lines.add(plugin.progression.level(player,
            session.progression.getLevel()));
        if (StoreMenus.activeSupporter(session.entitlements)) {
            lines.add(ui.text(player, "store.perk-name", "rank", session.entitlements.getSupporter().getDisplayName()));
            if (plugin.store.priority(player)) lines.add(ui.text(player, plugin.store.priorityKey()));
        }
        Long best = plugin.parkour.best(player);
        if (best != null) lines.add(ui.text(player, "parkour.best", "time", LobbyParkour.format(best)));
        return lines;
    }

    private List<Component> planLore(Player player, PlayerProfile profile) {
        return List.of(ui.text(player, "profile.plan-name", "plan", LobbyUi.label(profile.getPlan())),
            ui.text(player, "profile.quota", "used", Integer.toString(profile.getOwnedServers()),
                "max", Integer.toString(profile.getMaxOwnedServers())));
    }
}
