import { timestampDate, type Timestamp } from "@bufbuild/protobuf/wkt";
import { Link, useParams, useSearchParams } from "react-router-dom";
import { tournaments } from "./api";
import { Notice } from "./components";
import { TournamentFormat, TournamentMatchStatus, TournamentStatus, type Tournament, type TournamentMatch } from "./gen/nexus/v1/tournaments_pb";
import { useAction, useQuery } from "./hooks";
import { useSession } from "./session";

const formats: Record<number, string> = {
  [TournamentFormat.SINGLE_ELIMINATION]: "Single elimination",
  [TournamentFormat.DOUBLE_ELIMINATION]: "Double elimination",
  [TournamentFormat.SWISS]: "Swiss",
  [TournamentFormat.ROUND_ROBIN]: "Round robin",
};
const statuses: Record<number, string> = {
  [TournamentStatus.SCHEDULED]: "Scheduled",
  [TournamentStatus.SIGN_UP]: "Sign-ups open",
  [TournamentStatus.CHECK_IN]: "Check-in open",
  [TournamentStatus.RUNNING]: "In progress",
  [TournamentStatus.COMPLETE]: "Complete",
  [TournamentStatus.CANCELED]: "Canceled",
};
const matchStatuses: Record<number, string> = {
  [TournamentMatchStatus.PREPARING]: "Preparing",
  [TournamentMatchStatus.READY]: "Ready",
  [TournamentMatchStatus.DISPUTED]: "Under review",
  [TournamentMatchStatus.COMPLETE]: "Complete",
};
const dateFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });

function DateTime({ value }: { value?: Timestamp }) {
  if (!value) return null;
  const date = timestampDate(value);
  return <time dateTime={date.toISOString()}>{dateFormat.format(date)}</time>;
}

function displayId(id: string) {
  return id.split("-").map((word) => word ? word[0].toUpperCase() + word.slice(1) : "").join(" ");
}

function entryLabel(cup: Tournament, id: string) {
  const entry = cup.entries.find((candidate) => candidate.id === id);
  return entry?.players.map((member) => member.name || member.uuid.slice(0, 8)).join(" + ") || "Bye";
}

export function TournamentList() {
  const [params, setParams] = useSearchParams();
  const pageToken = params.get("after") || "";
  const query = useQuery((signal) => tournaments.listTournaments({ pageToken }, { signal }), [pageToken]);
  const nextPage = query.data?.nextPageToken;
  return <section>
    <div className="section-head"><div><h1>Tournaments</h1><p>Enter a cup and follow match assignments and results.</p></div>
      <Link className="button" to="/events">Events calendar</Link></div>
    <Notice>{query.error}</Notice>
    {query.loading ? <p role="status">Loading tournaments…</p> : query.data && <>
      {query.data.tournaments.length === 0 && <p className="card empty">No tournaments on this page.</p>}
      <div className="cup-grid">
        {query.data.tournaments.map((cup) => <article className="card cup-card" key={cup.id}>
          <span className="cup-status">{statuses[cup.status]}</span>
          <h2><Link to={`/tournaments/${cup.id}`}>{cup.rules?.name}</Link></h2>
          {cup.rules && <p>{displayId(cup.rules.game)} · {displayId(cup.rules.mode)} · {formats[cup.rules.format]}</p>}
          <p><DateTime value={cup.rules?.startsAt} /></p>
          <Link to={`/tournaments/${cup.id}`}>View bracket</Link>
        </article>)}
      </div>
      <div className="cup-actions">
        {pageToken && <button className="button" onClick={() => setParams({})}>First page</button>}
        {nextPage && <button className="button" onClick={() => setParams({ after: nextPage })}>Next page</button>}
      </div>
    </>}
  </section>;
}

export function TournamentBracket() {
  const id = useParams().id || "";
  const session = useSession();
  const viewer = session.session?.player?.uuid;
  const query = useQuery((signal) => tournaments.getTournament({ tournamentId: id }, { signal }), [id], 10_000);
  const action = useAction();
  const cup = query.data?.tournament;
  if (!cup?.rules) return <section><Link to="/tournaments">All tournaments</Link><Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading bracket…</p>}</section>;
  const { rules } = cup;
  const entry = cup.entries.find((candidate) => candidate.players.some((p) => p.uuid === viewer));
  const rounds = new Map<number, TournamentMatch[]>();
  for (const match of cup.matches) {
    const group = rounds.get(match.round);
    if (group) group.push(match);
    else rounds.set(match.round, [match]);
  }
  const prize = rules.prize;
  return <section>
    <Link to="/tournaments">All tournaments</Link>
    <div className="section-head cup-heading"><div><span className="cup-status">{statuses[cup.status]}</span>
      <h1>{rules.name}</h1><p>{displayId(rules.game)} · {displayId(rules.mode)} · {formats[rules.format]} · Best of {rules.bestOf}</p></div>
      <DateTime value={rules.startsAt} /></div>
    <div className="card cup-card">
      <h2>Entry</h2>
      <p>{cup.entries.length} / {rules.maxEntries} entries · {rules.teamSize === 1 ? "Solo" : `Teams of ${rules.teamSize}`}</p>
      <p>Check-in begins <DateTime value={rules.checkInOpensAt} /></p>
      {entry && <p role="status">{entry.dropped ? "Entry dropped" : entry.checkedIn ? "Checked in" : "Entry registered"}</p>}
      {cup.status === TournamentStatus.SIGN_UP && !entry && (viewer
        ? <button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
          await tournaments.enterTournament({ tournamentId: id, playerUuid: viewer, party: rules.teamSize > 1 });
          query.reload();
        })}>{rules.teamSize > 1 ? "Enter current party" : "Sign up"}</button>
        : <Link className="button" to="/login">Sign in to enter</Link>)}
      {cup.status === TournamentStatus.CHECK_IN && entry && entry.id === viewer && !entry.checkedIn &&
        <button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
          await tournaments.checkInTournament({ tournamentId: id, playerUuid: viewer });
          query.reload();
        })}>Check in</button>}
      {prize && (prize.coins > 0n || prize.itemIds.length > 0) && <p>Champion rewards per player · {[
        prize.coins > 0n ? `${prize.coins.toLocaleString()} coins` : "", ...prize.itemIds.map(displayId),
      ].filter(Boolean).join(", ")}</p>}
    </div>
    <Notice>{action.error || query.error}</Notice>
    <div className="cup-heading">
      <h2>Bracket and results</h2>
      {cup.winnerEntryId && <p className="cup-status">Champion · {entryLabel(cup, cup.winnerEntryId)}</p>}
      {cup.matches.length === 0 && <p>Pairings appear after check-in closes.</p>}
    </div>
    <div className="cup-grid">
      {[...rounds].map(([round, matches]) => <section className="card cup-card" key={round}>
        <h3>Round {round} · {displayId(matches[0].bracket)}</h3>
        <ul className="cup-matches">{matches.map((match) => <li key={match.id}>
          <div className="cup-match"><span>{entryLabel(cup, match.firstEntryId)}</span>
            <strong>{match.firstWins}–{match.secondWins}</strong><span>{entryLabel(cup, match.secondEntryId)}</span></div>
          <p>{matchStatuses[match.status]}{match.winnerEntryId && ` · ${entryLabel(cup, match.winnerEntryId)} wins`}
            {match.resolution === "no-show" && " · No-show"}{match.resolution === "bye" && " · Bye"}</p>
          {match.status === TournamentMatchStatus.READY && (rules.featured || !!entry &&
            [match.firstEntryId, match.secondEntryId].includes(entry.id)) && <p>Join from the Nexus lobby.<br />
            <code>{`/lobby tournaments join ${id} ${match.id}`}{!entry ||
              ![match.firstEntryId, match.secondEntryId].includes(entry.id) ? " spectate" : ""}</code></p>}
        </li>)}</ul>
      </section>)}
    </div>
  </section>;
}

export function EventsCalendar() {
  const query = useQuery((signal) => tournaments.listSeasonalEvents({}, { signal }), [], 15_000);
  const events = (query.data?.events ?? []).slice().sort((a, b) => Number(
    (a.rules?.startsAt?.seconds ?? 0n) - (b.rules?.startsAt?.seconds ?? 0n)));
  return <section>
    <div className="section-head"><div><h1>Events calendar</h1><p>Seasonal modes, XP weekends and network community goals.</p></div>
      <Link className="button" to="/tournaments">Tournaments</Link></div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading events…</p>}
    {query.data && events.length === 0 && <p className="card empty">No events are scheduled.</p>}
    <div className="cup-grid">
      {events.map(({ rules, active, progress }) => rules && <article className="card cup-card" key={rules.id}>
        <span className="cup-status">{active ? "Live now" : (rules.endsAt && timestampDate(rules.endsAt).getTime() <= Date.now()) ? "Ended" : "Upcoming"}</span>
        <h2>{rules.name}</h2><p>{rules.description}</p>
        <p><DateTime value={rules.startsAt} /> to <DateTime value={rules.endsAt} /></p>
        {rules.xpMultiplier > 1 && <p>{rules.xpMultiplier}× experience</p>}
        {rules.featuredGame && <p>Featured mode · {displayId(rules.featuredGame)} {displayId(rules.featuredMode)}</p>}
        {rules.communityGoal > 0n && <label className="cup-goal">
          Community goal · {progress.toLocaleString()} / {rules.communityGoal.toLocaleString()} games
          <progress value={Number(progress)} max={Number(rules.communityGoal)} />
        </label>}
      </article>)}
    </div>
  </section>;
}
