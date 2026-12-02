import { timestampFromDate } from "@bufbuild/protobuf/wkt";
import { Code, ConnectError, type ConnectRouter, type ServiceImpl } from "@connectrpc/connect";
import { gameCatalog } from "./games";
import { GrowthService } from "./gen/nexus/v1/growth_pb";
import { BattlePassTrack, ProgressionPeriod, ProgressionService } from "./gen/nexus/v1/progression_pb";
import { GuildRole, SocialService } from "./gen/nexus/v1/social_pb";
import { type createMockStore, demoDay, demoPlayer } from "./mock-store";
import { seasonId } from "./store-model";

export const demoPlayers = [
  { uuid: "fca361de-95d3-4e3c-a057-606f51d370d1", name: "QuartzOwl" },
  { uuid: "09313922-968e-4c0e-bf06-ea66502de851", name: "MossyPixel" },
  demoPlayer,
  { uuid: "fd2a65e8-cc49-4a77-a424-74b9ded31062", name: "RedstoneEra" },
  { uuid: "c07d6cc7-5ab6-4608-9c5a-0d22088f8745", name: "BirchRiver" },
];
const guilds = [
  { guildId: "evergreen", name: "Evergreen", tag: "GROVE", xp: 38_540n, level: 9n, rank: 1 },
  { guildId: "skyforged", name: "Skyforged", tag: "SKY", xp: 29_220n, level: 7n, rank: 2 },
  { guildId: "redstone-labs", name: "Redstone Labs", tag: "LABS", xp: 22_800n, level: 6n, rank: 3 },
];
const stamp = (date: number) => timestampFromDate(new Date(date));

export function mountMockCommunity(router: ConnectRouter, store: ReturnType<typeof createMockStore>, signedIn: () => boolean,
  ranked: Pick<ServiceImpl<typeof ProgressionService>, "listRankedReviews" | "reviewRankedResult">) {
  const xp = 740n;
  function battlePass(season: string) {
    if (season && season !== seasonId) throw new ConnectError("Season unavailable.", Code.NotFound);
    const state = store.readState();
    const authenticated = signedIn();
    const tiers = [
      { tier: 1, requiredXp: 100n, freeReward: { coins: 100n }, premiumReward: { itemIds: ["music-note"] } },
      { tier: 2, requiredXp: 300n, freeReward: { coins: 150n }, premiumReward: { itemIds: ["ghost-light"] } },
      { tier: 3, requiredXp: 550n, freeReward: { itemIds: ["garden-path"] }, premiumReward: { gems: 50n } },
      { tier: 4, requiredXp: 900n, freeReward: { coins: 250n }, premiumReward: { itemIds: ["enchanters-arc"] } },
      { tier: 5, requiredXp: 1500n, freeReward: { itemIds: ["victory-lap"] }, premiumReward: { itemIds: ["supernova", "luminary-badge"] } },
    ];
    return {
      season: { id: seasonId, displayName: "Season 1", startsAt: stamp(Date.now() - 10 * demoDay), endsAt: stamp(Date.now() + 50 * demoDay) },
      xp: authenticated ? xp : 0n, premiumUnlocked: authenticated && state.pass,
      tiers: tiers.map((tier) => ({ ...tier, freeClaimed: authenticated && state.claimed.includes(`${tier.tier}/1`), premiumClaimed: authenticated && state.claimed.includes(`${tier.tier}/2`) })),
    };
  }

  router.service(ProgressionService, {
    ...ranked,
    getProgressionProfile: ({ playerUuid }) => {
      const index = demoPlayers.findIndex((player) => player.uuid === playerUuid);
      if (index < 0) throw new ConnectError("Player profile unavailable.", Code.NotFound);
      return { profile: {
        player: demoPlayers[index], seasonId, level: { level: 34 - index * 3, totalXp: 21690n, levelXp: 180n, nextLevelXp: 450n },
        games: gameCatalog.slice(0, 6).map(({ id }, game) => {
          const wins = BigInt(39 - index * 4 - game * 3);
          const lifetime = { games_played: wins * 4n, wins, kills: wins * 7n, deaths: wins * 3n };
          return { gameType: id, lifetime, season: { games_played: wins, wins: wins / 4n, kills: wins * 2n, deaths: wins / 2n } };
        }),
        ranks: [{ gameType: "skywars", mode: "ranked_solo", seasonId, rating: 1685 - index * 45, matches: 42, division: index < 2 ? "Diamond" : "Gold" }],
      } };
    },
    getProgressionLeaderboard: ({ period, gameType, statKey, limit }) => {
      const game = gameCatalog.findIndex(({ id }) => id === gameType);
      const multiplier = statKey === "kills" ? 7 : statKey === "deaths" ? 3 : statKey === "games_played" ? 4 : 1;
      const divisor = period === ProgressionPeriod.ALL_TIME ? 1 : period === ProgressionPeriod.DAILY ? 9 : Math.max(2, 6 - period);
      const entries = demoPlayers.map((player, index) => ({ player, rank: BigInt(index + 1),
        value: BigInt(Math.max(0, Math.floor((39 - index * 4 - game) * multiplier / divisor))) }));
      return { entries: entries.slice(0, limit), myRank: signedIn() ? entries[2] : undefined };
    },
    getBattlePass: ({ seasonId: id }) => ({ progress: battlePass(id) }),
    claimBattlePassReward: ({ seasonId: id, tier, track }) => {
      const state = store.account();
      const pass = battlePass(id);
      const entry = pass.tiers.find((item) => item.tier === tier);
      const reward = track === BattlePassTrack.FREE ? entry?.freeReward : track === BattlePassTrack.PREMIUM && state.pass ? entry?.premiumReward : undefined;
      if (!entry || xp < entry.requiredXp || !reward) throw new ConnectError("This reward is locked.", Code.FailedPrecondition);
      const key = `${tier}/${track}`;
      if (!state.claimed.includes(key)) {
        state.claimed.push(key);
        if ("coins" in reward && reward.coins) state.coins += Number(reward.coins);
        if ("gems" in reward && reward.gems) state.gems += Number(reward.gems);
        if (reward.itemIds) state.items = [...new Set([...state.items, ...reward.itemIds])];
        store.save(state);
      }
      return { tier: battlePass(id).tiers.find((item) => item.tier === tier) };
    },
  });

  router.service(SocialService, {
    getGuildTags: ({ playerUuids }) => ({ tags: playerUuids.flatMap((playerUuid) => {
      const index = demoPlayers.findIndex((player) => player.uuid === playerUuid);
      const guild = index < 0 ? undefined : guilds[index % 2];
      return guild ? [{ playerUuid, guildId: guild.guildId, tag: guild.tag }] : [];
    }) }),
    getGuildLeaderboard: ({ limit }) => ({ entries: guilds.slice(0, limit || 20) }),
    getSocialGuild: () => {
      store.account();
      const { guildId, name, tag, xp, level } = guilds[0];
      return { guild: { id: guildId, name, tag, xp, level, motd: "Weekly friendlies in the lobby.", members: [
        { player: demoPlayers[0], role: GuildRole.MASTER }, { player: demoPlayer, role: GuildRole.MEMBER },
      ] } };
    },
  });

  router.service(GrowthService, {
    getGrowthAnalytics: ({ fromDay, untilDay }) => {
      store.admin();
      const size = Math.max(0, Math.min(90, (Date.parse(untilDay) - Date.parse(fromDay)) / demoDay));
      const days = Array.from({ length: size }, (_, i) => ({
        day: new Date(Date.parse(fromDay) + i * demoDay).toISOString().slice(0, 10),
        dau: BigInt(518 + i * 3 % 120), firstSeen: BigInt(38 + i * 7 % 27), checkoutPlayers: BigInt(42 + i * 5 % 28), payingPlayers: BigInt(17 + i * 2 % 19),
      }));
      const revenue = days.flatMap(({ day }, i) => [
        { day, currency: "usd", productId: "gems-1100", grossMinor: 999n * BigInt(6 + i * 3 % 10), refundedMinor: i % 5 === 0 ? 999n : 0n, purchaseCount: BigInt(6 + i * 3 % 10) },
        { day, currency: "usd", productId: "supporter", grossMinor: 499n * BigInt(6 + i * 2 % 12), refundedMinor: i % 6 === 0 ? 499n : 0n, purchaseCount: BigInt(6 + i * 2 % 12) },
        { day, currency: "usd", productId: "season-1-premium", grossMinor: 699n * BigInt(5 + i * 7 % 10), refundedMinor: 0n, purchaseCount: BigInt(5 + i * 7 % 10) },
      ]);
      return { days, revenue };
    },
  });
}
