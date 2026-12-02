package us.jcedeno.nexus.lobby;

import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.growth.GrowthClient;
import us.jcedeno.nexus.proto.v1.*;

/** Configured rewards entry point backed by GrowthService. */
final class RewardMenus {
    interface Backend {
        CompletableFuture<DailyReward> daily(String player);
        CompletableFuture<DailyReward> claim(String player, String day);
        CompletableFuture<GetVoteStatusResponse> votes(String player);
    }

    record Managed(GrowthClient client) implements Backend {
        @Override public CompletableFuture<DailyReward> daily(String player) {
            return client.getDailyReward(UUID.fromString(player));
        }

        @Override public CompletableFuture<DailyReward> claim(String player, String day) {
            return client.claimDailyReward(UUID.fromString(player), LocalDate.parse(day));
        }

        @Override public CompletableFuture<GetVoteStatusResponse> votes(String player) {
            return client.getVoteStatus(UUID.fromString(player));
        }
    }

    static final class Standalone implements Backend {
        private final Map<String, String> claimed = new HashMap<>();
        private final StoreBackend.Standalone economy;

        Standalone(StoreBackend.Standalone economy) { this.economy = economy; }

        @Override public CompletableFuture<DailyReward> daily(String player) {
            String day = LocalDate.now(ZoneOffset.UTC).toString();
            boolean received = day.equals(claimed.get(player));
            return CompletableFuture.completedFuture(DailyReward.newBuilder().setDay(day)
                .addAllCalendarCoins(List.of(25L, 50L, 75L, 100L, 125L, 150L, 175L))
                .setRewardCoins(25).setStreak(received ? 1 : 0).setClaimed(received).build());
        }

        @Override public CompletableFuture<DailyReward> claim(String player, String day) {
            if (LocalDate.now(ZoneOffset.UTC).toString().equals(day) && !day.equals(claimed.put(player, day)))
                economy.grant(player, 25, 0);
            return daily(player);
        }

        @Override public CompletableFuture<GetVoteStatusResponse> votes(String player) {
            return CompletableFuture.completedFuture(GetVoteStatusResponse.getDefaultInstance());
        }
    }

    private final LobbyPlugin plugin;
    private final LobbyUi ui;
    private final Backend backend;
    private final AsyncCache<String, DailyReward> daily = new AsyncCache<>(Duration.ofSeconds(10));
    private final AsyncCache<String, GetVoteStatusResponse> votes = new AsyncCache<>(Duration.ofSeconds(15));

    RewardMenus(LobbyPlugin plugin, Backend backend) {
        this.plugin = plugin;
        this.ui = plugin.ui;
        this.backend = backend;
    }

    void forget(String player) {
        daily.invalidate(player);
        votes.invalidate(player);
    }

    void open(Player player) {
        String id = LobbyPlayers.id(player);
        ui.load(player, "daily-reward", () -> plugin.playerMenus.profile(player), () -> daily.get(id, () -> backend.daily(id)),
            (screen, reward) -> {
                if (reward.getDay().isBlank()) {
                    screen.notice(Material.BARRIER, "reward.unavailable");
                    return;
                }
                screen.tile("today", 4, Material.SUNFLOWER, ui.text(player, "reward.today",
                    "day", reward.getDay()), List.of(ui.text(player, "reward.streak", "streak", Integer.toString(reward.getStreak())),
                        ui.text(player, "store.coins", "price", Long.toString(reward.getRewardCoins()))), null);
                for (int i = 0; i < Math.min(reward.getCalendarCoinsCount(), LobbyUi.GRID.size()); i++) {
                    screen.tile("day-" + (i + 1), LobbyUi.GRID.get(i), Material.GOLD_NUGGET,
                        ui.text(player, "reward.day", "day", Integer.toString(i + 1)), List.of(
                            ui.text(player, "store.coins", "price", Long.toString(reward.getCalendarCoins(i)))), null);
                }
                if (reward.getSupporterGrace()) screen.tile("grace", 8, Material.NETHER_STAR,
                    ui.text(player, "reward.grace"), List.of(), null);
                String state = reward.getRewardPending() ? "reward.pending" : reward.getClaimed() ? "reward.claimed" : "reward.claim";
                screen.tile("claim", 49, Material.SUNFLOWER, ui.text(player, state), List.of(),
                    !reward.getClaimed() || reward.getRewardPending() ? () -> claim(screen, reward.getDay()) : null);
                screen.action("votes", 53, Material.PAPER, "reward.votes", () -> votes(player));
            });
    }

    private void claim(LobbyUi.Screen screen, String day) {
        Player player = screen.player;
        String id = LobbyPlayers.id(player);
        plugin.mutate(player, () -> backend.claim(id, day), result -> {
            daily.invalidate(id);
            plugin.store.refresh(player);
            ui.say(player, result.getRewardPending() ? "reward.pending" : result.getClaimed() ? "reward.claimed" : "reward.unavailable");
            if (screen.active()) open(player);
        }, error -> {
            daily.invalidate(id);
            plugin.error(player, error);
            if (screen.active()) open(player);
        });
    }

    private void votes(Player player) {
        String id = LobbyPlayers.id(player);
        ui.load(player, "votes", () -> open(player), () -> votes.get(id, () -> backend.votes(id)), (screen, status) -> {
            screen.tile("party", 4, Material.FIREWORK_ROCKET, ui.text(player, "reward.vote-party",
                "votes", Long.toString(status.getPartyVotes()), "target", Long.toString(status.getPartyThreshold())), List.of(), null);
            for (int i = 0; i < Math.min(status.getSitesCount(), LobbyUi.GRID.size()); i++) {
                var site = status.getSites(i);
                String url = voteUrl(site.getUrl());
                screen.tile("vote-" + site.getId(), LobbyUi.GRID.get(i), Material.PAPER,
                    ui.text(player, "social.person", "name", site.getDisplayName()), List.of(
                        ui.text(player, "store.coins", "price", Long.toString(site.getRewardCoins()))),
                    url.isBlank() ? null : () -> player.sendMessage(ui.text(player, "reward.open-vote",
                        "site", site.getDisplayName()).clickEvent(ClickEvent.openUrl(url))));
            }
            if (status.getSitesCount() == 0) screen.notice(Material.PAPER, "reward.no-votes");
        });
    }

    private static String voteUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                ? uri.toASCIIString() : "";
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }
}
