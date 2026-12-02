import { clone, create } from "@bufbuild/protobuf";
import { timestampFromDate } from "@bufbuild/protobuf/wkt";
import { Code, ConnectError, type ConnectRouter } from "@connectrpc/connect";
import {
  SeasonalEventSchema, TournamentEntrySchema, TournamentFormat, TournamentMatchStatus,
  TournamentSchema, TournamentService, TournamentStatus,
} from "./gen/nexus/v1/tournaments_pb";

const since = (hours: number) => timestampFromDate(new Date(Date.now() + hours * 3_600_000));

export function mountMockTournaments(router: ConnectRouter, viewer: () => { uuid: string; name: string } | undefined) {
  const playerA = { uuid: "46d03434-6090-4786-9ce4-93dee9a19a5a", name: "Cedar" };
  const playerB = { uuid: "2efa5d9c-1fcd-479d-a541-162c21ad80af", name: "Tide" };
  const cups = [
    create(TournamentSchema, { id: "weekend-duels", status: TournamentStatus.SIGN_UP, rules: {
      name: "Weekend Duels Cup", game: "duels", mode: "casual", format: TournamentFormat.SINGLE_ELIMINATION,
      bestOf: 3, teamSize: 1, maxEntries: 16, signupOpensAt: since(-12), checkInOpensAt: since(46), startsAt: since(48),
      prize: { coins: 250n },
    }, entries: [{ id: playerA.uuid, players: [playerA] }, { id: playerB.uuid, players: [playerB] }] }),
    create(TournamentSchema, { id: "twilight-bridge", status: TournamentStatus.COMPLETE, rules: {
      name: "Twilight Bridge Finals", game: "bridge", mode: "solo", format: TournamentFormat.SINGLE_ELIMINATION,
      bestOf: 3, teamSize: 1, maxEntries: 8, checkInOpensAt: since(-25), startsAt: since(-24),
    }, entries: [{ id: playerA.uuid, players: [playerA], wins: 1, seed: 1 }, { id: playerB.uuid, players: [playerB], losses: 1, seed: 2 }],
    winnerEntryId: playerA.uuid, matches: [{ id: "1-1", round: 1, bracket: "upper", firstEntryId: playerA.uuid,
      secondEntryId: playerB.uuid, firstWins: 2, winnerEntryId: playerA.uuid, status: TournamentMatchStatus.COMPLETE, resolution: "verified" }] }),
  ];
  function cupById(id: string) {
    const cup = cups.find((candidate) => candidate.id === id);
    if (!cup) throw new ConnectError("Tournament not found.", Code.NotFound);
    return cup;
  }
  router.service(TournamentService, {
    listTournaments: () => ({ tournaments: cups.map((cup) => ({ ...cup, entries: [], matches: [] })) }),
    getTournament: ({ tournamentId }) => ({ tournament: clone(TournamentSchema, cupById(tournamentId)) }),
    enterTournament: ({ tournamentId }) => {
      const player = viewer();
      if (!player) throw new ConnectError("Sign in to continue.", Code.Unauthenticated);
      const cup = cupById(tournamentId);
      if (cup.status !== TournamentStatus.SIGN_UP) throw new ConnectError("Sign-ups are closed.", Code.FailedPrecondition);
      let entry = cup.entries.find((candidate) => candidate.id === player.uuid);
      if (!entry) {
        entry = create(TournamentEntrySchema, { id: player.uuid, players: [player] });
        cup.entries.push(entry);
      }
      return { entry };
    },
    listSeasonalEvents: () => ({ events: [
      create(SeasonalEventSchema, { active: true, progress: 287n, rules: { id: "winter-games", name: "Winter Games",
        description: "Play verified games together to reach the community milestone.", startsAt: since(-8), endsAt: since(64),
        lobbyTheme: "winter", xpMultiplier: 2, communityGoal: 500n } }),
      create(SeasonalEventSchema, { rules: { id: "skywars-rotation", name: "SkyWars rotation",
        description: "Elytra Start takes the featured slot for the weekend.", startsAt: since(168), endsAt: since(216),
        featuredGame: "skywars", featuredMode: "elytra-start" } }),
    ] }),
  });
}
