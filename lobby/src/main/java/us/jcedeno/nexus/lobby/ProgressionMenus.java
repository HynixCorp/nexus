package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.BattlePassTrack.*;
import static us.jcedeno.nexus.proto.v1.ProgressionPeriod.*;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.proto.v1.*;

/** Renders progress, reward tracks, and claim actions from authoritative snapshots. */
final class ProgressionMenus {
    private static final int TIERS_PER_PAGE = 7;
    private final LobbyPlugin plugin;
    private final LobbyUi ui;
    private final ProgressionBackend backend;
    private final AsyncCache<String, ProgressionProfile> profiles = new AsyncCache<>(Duration.ofSeconds(15));
    private final AsyncCache<String, List<ProgressionQuest>> quests = new AsyncCache<>(Duration.ofSeconds(10));
    private final AsyncCache<String, BattlePassProgress> passes = new AsyncCache<>(Duration.ofSeconds(10));
    private final AsyncCache<GetProgressionLeaderboardRequest, GetProgressionLeaderboardResponse> boards;

    ProgressionMenus(LobbyPlugin plugin, ProgressionBackend backend) {
        this.plugin = plugin;
        this.ui = plugin.ui;
        this.backend = backend;
        boards = new AsyncCache<>(Duration.ofSeconds(Math.max(10, plugin.getConfig().getLong("refresh.leaderboard-seconds", 30))));
    }

    void forget(String player) {
        profiles.invalidate(player);
        quests.invalidate(player);
        passes.invalidate(player);
    }

    void refreshProfile(Player player) {
        var session = plugin.players.session(player);
        if (session == null) return;
        String id = LobbyPlayers.id(player);
        plugin.receive(player, profiles.get(id, () -> backend.profile(id)), value -> session.progression = value, ignored -> {});
    }

    void refreshPass(String player) {
        passes.invalidate(player);
    }

    CompletableFuture<GetProgressionLeaderboardResponse> leaderboard(GetProgressionLeaderboardRequest request) {
        return boards.get(request, () -> backend.leaderboard(request));
    }

    void quests(Player player, ProgressionPeriod period, int page) {
        String id = LobbyPlayers.id(player);
        ui.load(player, "quests", () -> plugin.playerMenus.profile(player), () -> quests.get(id, () -> backend.quests(id)),
            (screen, response) -> {
                screen.action("daily", 3, Material.SUNFLOWER, "progress.daily", () -> quests(player, PROGRESSION_PERIOD_DAILY, 0));
                screen.action("weekly", 5, Material.CLOCK, "progress.weekly", () -> quests(player, PROGRESSION_PERIOD_WEEKLY, 0));
                var all = response.stream().filter(quest -> quest.getPeriod() == period).toList();
                var rows = DirectoryQuery.slice(all, page, LobbyUi.GRID.size());
                for (int i = 0; i < rows.size(); i++) {
                    ProgressionQuest quest = rows.get(i);
                    var lore = questLore(player, quest, Instant.now());
                    boolean canClaim = questState(quest, Instant.now()) == ClaimState.CLAIM;
                    screen.tile("quest-" + quest.getDefinitionId(), LobbyUi.GRID.get(i), canClaim ? Material.EMERALD : Material.PAPER,
                        ui.text(player, "progress.title", "title", quest.getDisplayName()), lore,
                        canClaim ? () -> claim(screen, () -> backend.claimQuest(id, quest.getId()), () -> quests(player, period, page)) : null);
                }
                if (rows.isEmpty()) screen.notice(Material.PAPER, "progress.empty-quests");
                screen.pager(page + 1, page > 0 ? () -> quests(player, period, page - 1) : null,
                    (page + 1) * LobbyUi.GRID.size() < all.size() ? () -> quests(player, period, page + 1) : null);
            });
    }

    void pass(Player player, int page) {
        String id = LobbyPlayers.id(player);
        ui.load(player, "pass", () -> plugin.playerMenus.profile(player), () -> passes.get(id, () -> backend.pass(id)),
            (screen, progress) -> {
                if (!progress.hasSeason()) {
                    screen.notice(Material.BARRIER, "progress.no-season");
                    return;
                }
                screen.tile("season", 4, Material.WRITABLE_BOOK, ui.text(player, "progress.title", "title",
                    progress.getSeason().getDisplayName()), List.of(ui.text(player, "progress.xp", "xp", Long.toString(progress.getXp()))), null);
                screen.tile("free", 9, Material.CHEST, ui.text(player, "progress.free"), List.of(), null);
                screen.tile("premium-label", 18, Material.ENDER_CHEST, ui.text(player, "progress.premium"), List.of(), null);
                var tiers = DirectoryQuery.slice(progress.getTiersList(), page, TIERS_PER_PAGE);
                for (int i = 0; i < tiers.size(); i++) {
                    BattlePassTier tier = tiers.get(i);
                    track(screen, progress, tier, BATTLE_PASS_TRACK_FREE, 10 + i, page);
                    track(screen, progress, tier, BATTLE_PASS_TRACK_PREMIUM, 19 + i, page);
                }
                if (tiers.isEmpty()) screen.notice(Material.PAPER, "progress.no-tiers");
                if (!progress.getPremiumUnlocked()) screen.action("premium", 53, Material.AMETHYST_SHARD, "progress.unlock",
                    () -> plugin.store.premium(player, progress.getSeason().getId(), () -> pass(player, page)));
                screen.pager(page + 1, page > 0 ? () -> pass(player, page - 1) : null,
                    (page + 1) * TIERS_PER_PAGE < progress.getTiersCount() ? () -> pass(player, page + 1) : null);
            });
    }

    private void track(LobbyUi.Screen screen, BattlePassProgress progress, BattlePassTier tier, BattlePassTrack track,
                       int slot, int page) {
        boolean premium = track == BATTLE_PASS_TRACK_PREMIUM;
        boolean hasReward = premium ? tier.hasPremiumReward() : tier.hasFreeReward();
        if (!hasReward) return;
        Player player = screen.player;
        var state = tierState(progress, tier, track);
        var lore = tierLore(player, progress, tier, track);
        screen.tile(track.name() + "-" + tier.getTier(), slot, premium ? Material.ENDER_CHEST : Material.CHEST,
            ui.text(player, "progress.tier", "tier", Integer.toString(tier.getTier())), lore,
            state == ClaimState.CLAIM ? () -> claim(screen, () -> backend.claimTier(LobbyPlayers.id(player),
                progress.getSeason().getId(), tier.getTier(), track), () -> pass(player, page)) : null);
    }

    List<Component> questLore(Player player, ProgressionQuest quest, Instant now) {
        var lore = new ArrayList<Component>();
        lore.add(ui.text(player, "progress.quest-count", "current", Long.toString(quest.getProgress()),
            "target", Long.toString(quest.getTarget()), "stat", LobbyUi.label(quest.getStatKey())));
        if (!quest.getGameType().isBlank()) lore.add(ui.text(player, "progress.quest-game", "game", ui.gameName(quest.getGameType())));
        if (quest.hasExpiresAt()) lore.add(ui.text(player, "progress.expires", "date",
            Instant.ofEpochSecond(quest.getExpiresAt().getSeconds()).atOffset(ZoneOffset.UTC).toLocalDateTime()
                .format(java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm"))));
        lore.addAll(reward(player, quest.getReward()));
        lore.add(ui.text(player, questState(quest, now).key));
        return lore;
    }

    List<Component> tierLore(Player player, BattlePassProgress progress, BattlePassTier tier, BattlePassTrack track) {
        var prize = track == BATTLE_PASS_TRACK_PREMIUM ? tier.getPremiumReward() : tier.getFreeReward();
        var lore = new ArrayList<>(reward(player, prize));
        lore.add(ui.text(player, "progress.required-xp", "xp", Long.toString(tier.getRequiredXp())));
        lore.add(ui.text(player, tierState(progress, tier, track).key));
        return lore;
    }

    private void claim(LobbyUi.Screen screen, Supplier<CompletableFuture<?>> action, Runnable redraw) {
        Player player = screen.player;
        plugin.mutate(player, () -> action.get().thenApply(ignored -> true), ignored -> {
            forget(LobbyPlayers.id(player));
            refreshProfile(player);
            plugin.store.refresh(player);
            ui.say(player, "progress.reward-claimed");
            if (screen.active()) redraw.run();
        }, error -> plugin.error(player, error));
    }

    Component level(Player player, ProgressionLevel level) {
        return level.getNextLevelXp() > 0
            ? ui.text(player, "progress.level", "level", Integer.toString(level.getLevel()), "xp", Long.toString(level.getLevelXp()),
                "next", Long.toString(level.getNextLevelXp()))
            : ui.text(player, "progress.level-only", "level", Integer.toString(level.getLevel()));
    }

    String period(Audience audience, ProgressionPeriod period) {
        return ui.plain(audience, "progress.period." + period.name().replace("PROGRESSION_PERIOD_", "").toLowerCase(java.util.Locale.ROOT));
    }

    List<Component> reward(Player player, ProgressionReward reward) {
        var lines = new ArrayList<Component>();
        if (reward.getCoins() > 0) lines.add(ui.text(player, "store.coins", "price", Long.toString(reward.getCoins())));
        if (reward.getGems() > 0) lines.add(ui.text(player, "store.gem-price", "price", Long.toString(reward.getGems())));
        reward.getItemIdsList().forEach(item -> lines.add(ui.text(player, "store.contains", "item", LobbyUi.label(item))));
        return lines;
    }

    enum ClaimState {
        CLAIM("progress.claim"), CLAIMED("progress.claimed"), LOCKED("progress.locked"),
        EXPIRED("progress.expired"), PREMIUM("progress.premium-locked");

        final String key;

        ClaimState(String key) { this.key = key; }
    }

    static ClaimState questState(ProgressionQuest quest, Instant now) {
        if (quest.getClaimed()) return ClaimState.CLAIMED;
        if (quest.hasExpiresAt() && !now.isBefore(Instant.ofEpochSecond(quest.getExpiresAt().getSeconds(),
            quest.getExpiresAt().getNanos()))) return ClaimState.EXPIRED;
        return quest.getProgress() >= quest.getTarget() ? ClaimState.CLAIM : ClaimState.LOCKED;
    }

    static ClaimState tierState(BattlePassProgress progress, BattlePassTier tier, BattlePassTrack track) {
        boolean premium = track == BATTLE_PASS_TRACK_PREMIUM;
        if (premium ? tier.getPremiumClaimed() : tier.getFreeClaimed()) return ClaimState.CLAIMED;
        if (premium && !progress.getPremiumUnlocked()) return ClaimState.PREMIUM;
        return progress.getXp() >= tier.getRequiredXp() ? ClaimState.CLAIM : ClaimState.LOCKED;
    }
}
