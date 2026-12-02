package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.BattlePassTrack.*;
import static us.jcedeno.nexus.proto.v1.ProgressionPeriod.*;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import com.google.protobuf.Timestamp;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.proto.v1.*;

/** Progress, reward claims, and rankings for the lobby's progression screens. */
interface ProgressionBackend {
    CompletableFuture<ProgressionProfile> profile(String player);
    CompletableFuture<List<ProgressionQuest>> quests(String player);
    CompletableFuture<?> claimQuest(String player, String quest);
    CompletableFuture<BattlePassProgress> pass(String player);
    CompletableFuture<?> claimTier(String player, String season, int tier, BattlePassTrack track);
    CompletableFuture<GetProgressionLeaderboardResponse> leaderboard(GetProgressionLeaderboardRequest request);

    record Managed(ProgressionClient client) implements ProgressionBackend {
        @Override public CompletableFuture<ProgressionProfile> profile(String player) {
            UUID id = UUID.fromString(player);
            return client.getProfile(id, id);
        }

        @Override public CompletableFuture<List<ProgressionQuest>> quests(String player) {
            return client.getQuests(UUID.fromString(player), "");
        }

        @Override public CompletableFuture<?> claimQuest(String player, String quest) {
            return client.claimQuest(UUID.fromString(player), quest);
        }

        @Override public CompletableFuture<BattlePassProgress> pass(String player) {
            return client.getBattlePass(UUID.fromString(player), "");
        }

        @Override public CompletableFuture<?> claimTier(String player, String season, int tier, BattlePassTrack track) {
            return client.claimBattlePassReward(UUID.fromString(player), season, tier, track);
        }

        @Override public CompletableFuture<GetProgressionLeaderboardResponse> leaderboard(GetProgressionLeaderboardRequest request) {
            return client.getLeaderboard(request);
        }
    }

    final class Standalone implements ProgressionBackend {
        private record Claim(String player, String reward) {}
        private final Set<Claim> claimed = new HashSet<>();
        private final StoreBackend.Standalone economy;
        private static final String SEASON = "season-1";
        private static final ProgressionReward REWARD = ProgressionReward.newBuilder().setCoins(25).build();

        Standalone(StoreBackend.Standalone economy) {
            this.economy = economy;
        }

        @Override public CompletableFuture<ProgressionProfile> profile(String player) {
            return CompletableFuture.completedFuture(ProgressionProfile.newBuilder().setSeasonId(SEASON)
                .setLevel(ProgressionLevel.newBuilder().setLevel(2).setLevelXp(50).setNextLevelXp(100))
                .addGames(ProgressionGameStats.newBuilder().setGameType("duels").putLifetime("wins", 3).putSeason("wins", 1))
                .addRanks(ProgressionRank.newBuilder().setGameType("duels").setMode("ranked").setDivision("Bronze").setRating(900))
                .build());
        }

        @Override public CompletableFuture<List<ProgressionQuest>> quests(String player) {
            var expires = Timestamp.newBuilder().setSeconds(Instant.now().plusSeconds(86400).getEpochSecond());
            return CompletableFuture.completedFuture(List.of(
                ProgressionQuest.newBuilder().setId("sample-daily").setDisplayName("Play a match")
                    .setPeriod(PROGRESSION_PERIOD_DAILY).setProgress(1).setTarget(1).setExpiresAt(expires).setReward(REWARD)
                    .setClaimed(claimed.contains(new Claim(player, "sample-daily"))).build(),
                ProgressionQuest.newBuilder().setId("sample-weekly").setDisplayName("Win five games")
                    .setPeriod(PROGRESSION_PERIOD_WEEKLY).setProgress(1).setTarget(5).setExpiresAt(expires).setReward(REWARD).build()));
        }

        @Override public CompletableFuture<?> claimQuest(String player, String quest) {
            if (quest.equals("sample-daily") && claimed.add(new Claim(player, quest))) economy.grant(player, 25, 0);
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletableFuture<BattlePassProgress> pass(String player) {
            boolean premium = economy.entitlements(player).resultNow().getPremiumSeasonIdsList().contains(SEASON);
            return CompletableFuture.completedFuture(BattlePassProgress.newBuilder()
                .setSeason(ProgressionSeason.newBuilder().setId(SEASON).setDisplayName("Season 1")).setXp(120)
                .setPremiumUnlocked(premium).addTiers(BattlePassTier.newBuilder().setTier(1).setRequiredXp(100)
                    .setFreeReward(REWARD).setPremiumReward(REWARD)
                    .setFreeClaimed(claimed.contains(new Claim(player, BATTLE_PASS_TRACK_FREE.name())))
                    .setPremiumClaimed(claimed.contains(new Claim(player, BATTLE_PASS_TRACK_PREMIUM.name()))))
                .addTiers(BattlePassTier.newBuilder().setTier(2).setRequiredXp(200).setFreeReward(REWARD).setPremiumReward(REWARD))
                .build());
        }

        @Override public CompletableFuture<?> claimTier(String player, String season, int tier, BattlePassTrack track) {
            boolean premium = economy.entitlements(player).resultNow().getPremiumSeasonIdsList().contains(season);
            if (season.equals(SEASON) && tier == 1 && (track == BATTLE_PASS_TRACK_FREE || track == BATTLE_PASS_TRACK_PREMIUM && premium)
                && claimed.add(new Claim(player, track.name()))) economy.grant(player, 25, 0);
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletableFuture<GetProgressionLeaderboardResponse> leaderboard(GetProgressionLeaderboardRequest request) {
            if (request.getGameType().equals("parkour"))
                return CompletableFuture.completedFuture(GetProgressionLeaderboardResponse.getDefaultInstance());
            return CompletableFuture.completedFuture(GetProgressionLeaderboardResponse.newBuilder()
                .addEntries(ProgressionLeaderboardEntry.newBuilder().setRank(1).setValue(12)
                    .setPlayer(PlayerRef.newBuilder().setName("MossyPlayer")))
                .build());
        }
    }
}
