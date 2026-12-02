import { useLanguage } from "./language";
import { currentLanguage, translate } from "./i18n";
import { virtualPrice } from "./store-model";
import { EconomyCurrency } from "./gen/nexus/v1/economy_pb";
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

function DateTime({ value }: { value?: Timestamp }) {
  const { locale } = useLanguage();
  if (!value) return null;
  const date = timestampDate(value);
  return <time dateTime={date.toISOString()}>{date.toLocaleString(locale, { dateStyle: "medium", timeStyle: "short" })}</time>;
}

function displayId(id: string) {
  return id.split("-").map((word) => word ? word[0].toUpperCase() + word.slice(1) : "").join(" ");
}

function entryLabel(cup: Tournament, id: string) {
  const entry = cup.entries.find((candidate) => candidate.id === id);
  return entry?.players.map((member) => member.name || member.uuid.slice(0, 8)).join(" + ") || translate("Bye");
}

export function TournamentList() {
  const { t } = useLanguage();
  const [params, setParams] = useSearchParams();
  const pageToken = params.get("after") || "";
  const query = useQuery((signal) => tournaments.listTournaments({ pageToken }, { signal }), [pageToken]);
  const nextPage = query.data?.nextPageToken;
  return <section>
    <div className="section-head"><div><h1>{t("Tournaments")}</h1><p>{t("Enter a cup and follow match assignments and results.")}</p></div>
      <Link className="button" to="/events">{t("Events calendar")}</Link></div>
    <Notice>{query.error}</Notice>
    {query.loading ? <p role="status">{t("Loading tournaments…")}</p> : query.data && <>
      {query.data.tournaments.length === 0 && <p className="card empty">{t("No tournaments on this page.")}</p>}
      <div className="cup-grid">
        {query.data.tournaments.map((cup) => <article className="card cup-card" key={cup.id}>
          <span className="cup-status">{t(statuses[cup.status])}</span>
          <h2><Link to={`/tournaments/${cup.id}`}>{cup.rules?.name}</Link></h2>
          {cup.rules && <p>{displayId(cup.rules.game)} · {displayId(cup.rules.mode)} · {t(formats[cup.rules.format])}</p>}
          <p><DateTime value={cup.rules?.startsAt} /></p>
          <Link to={`/tournaments/${cup.id}`}>{t("View bracket")}</Link>
        </article>)}
      </div>
      <div className="cup-actions">
        {pageToken && <button className="button" onClick={() => setParams({})}>{t("First page")}</button>}
        {nextPage && <button className="button" onClick={() => setParams({ after: nextPage })}>{t("Next page")}</button>}
      </div>
    </>}
  </section>;
}

export function TournamentBracket() {
  const { t } = useLanguage();
  const id = useParams().id || "";
  const session = useSession();
  const viewer = session.session?.player?.uuid;
  const query = useQuery((signal) => tournaments.getTournament({ tournamentId: id }, { signal }), [id], 10_000);
  const action = useAction();
  const cup = query.data?.tournament;
  if (!cup?.rules) return <section><Link to="/tournaments">{t("All tournaments")}</Link><Notice>{query.error}</Notice>
    {query.loading && <p role="status">{t("Loading bracket…")}</p>}</section>;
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
    <Link to="/tournaments">{t("All tournaments")}</Link>
    <div className="section-head cup-heading"><div><span className="cup-status">{t(statuses[cup.status])}</span>
      <h1>{rules.name}</h1><p>{displayId(rules.game)} · {displayId(rules.mode)} · {t(formats[rules.format])} {t("· Best of")} {rules.bestOf}</p></div>
      <DateTime value={rules.startsAt} /></div>
    <div className="card cup-card">
      <h2>{t("Entry")}</h2>
      <p>{cup.entries.length} / {rules.maxEntries} {t("entries ·")} {rules.teamSize === 1 ? t("Solo") : t("Teams of {size}", { size: rules.teamSize })}</p>
      <p>{t("Check-in begins")} <DateTime value={rules.checkInOpensAt} /></p>
      {entry && <p role="status">{entry.dropped ? t("Entry dropped") : entry.checkedIn ? t("Checked in") : t("Entry registered")}</p>}
      {cup.status === TournamentStatus.SIGN_UP && !entry && (viewer
        ? <button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
          await tournaments.enterTournament({ tournamentId: id, playerUuid: viewer, party: rules.teamSize > 1 });
          query.reload();
        })}>{rules.teamSize > 1 ? t("Enter current party") : t("Sign up")}</button>
        : <Link className="button" to="/login">{t("Sign in to enter")}</Link>)}
      {cup.status === TournamentStatus.CHECK_IN && entry && entry.id === viewer && !entry.checkedIn &&
        <button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
          await tournaments.checkInTournament({ tournamentId: id, playerUuid: viewer });
          query.reload();
        })}>{t("Check in")}</button>}
      {prize && (prize.coins > 0n || prize.itemIds.length > 0) && <p>{t("Champion rewards per player ·")} {[
        prize.coins > 0n ? virtualPrice(prize.coins, EconomyCurrency.COINS) : "", ...prize.itemIds.map(displayId),
      ].filter(Boolean).join(", ")}</p>}
    </div>
    <Notice>{action.error || query.error}</Notice>
    <div className="cup-heading">
      <h2>{t("Bracket and results")}</h2>
      {cup.winnerEntryId && <p className="cup-status">{t("Champion ·")} {entryLabel(cup, cup.winnerEntryId)}</p>}
      {cup.matches.length === 0 && <p>{t("Pairings appear after check-in closes.")}</p>}
    </div>
    <div className="cup-grid">
      {[...rounds].map(([round, matches]) => <section className="card cup-card" key={round}>
        <h3>{t("Round")} {round} · {displayId(matches[0].bracket)}</h3>
        <ul className="cup-matches">{matches.map((match) => <li key={match.id}>
          <div className="cup-match"><span>{entryLabel(cup, match.firstEntryId)}</span>
            <strong>{match.firstWins}–{match.secondWins}</strong><span>{entryLabel(cup, match.secondEntryId)}</span></div>
          <p>{t(matchStatuses[match.status])}{match.winnerEntryId && t(" · {winner} wins", { winner: entryLabel(cup, match.winnerEntryId) })}
            {match.resolution === "no-show" && t(" · No-show")}{match.resolution === "bye" && t(" · Bye")}</p>
          {match.status === TournamentMatchStatus.READY && (rules.featured || !!entry &&
            [match.firstEntryId, match.secondEntryId].includes(entry.id)) && <p>{t("Join from the Nexus lobby.")}<br />
            <code>{`/lobby tournaments join ${id} ${match.id}`}{!entry ||
              ![match.firstEntryId, match.secondEntryId].includes(entry.id) ? " spectate" : ""}</code></p>}
        </li>)}</ul>
      </section>)}
    </div>
  </section>;
}

export function EventsCalendar() {
  const { t } = useLanguage();
  const query = useQuery((signal) => tournaments.listSeasonalEvents({}, { signal }), [], 15_000);
  const events = (query.data?.events ?? []).slice().sort((a, b) => Number(
    (a.rules?.startsAt?.seconds ?? 0n) - (b.rules?.startsAt?.seconds ?? 0n)));
  return <section>
    <div className="section-head"><div><h1>{t("Events calendar")}</h1><p>{t("Seasonal modes, XP weekends and network community goals.")}</p></div>
      <Link className="button" to="/tournaments">{t("Tournaments")}</Link></div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">{t("Loading events…")}</p>}
    {query.data && events.length === 0 && <p className="card empty">{t("No events are scheduled.")}</p>}
    <div className="cup-grid">
      {events.map(({ rules, active, progress }) => rules && <article className="card cup-card" key={rules.id}>
        <span className="cup-status">{active ? t("Live now") : (rules.endsAt && timestampDate(rules.endsAt).getTime() <= Date.now()) ? t("Ended") : t("Upcoming")}</span>
        <h2>{rules.name}</h2><p>{rules.description}</p>
        <p><DateTime value={rules.startsAt} /> {t("to")} <DateTime value={rules.endsAt} /></p>
        {rules.xpMultiplier > 1 && <p>{rules.xpMultiplier}{t("× experience")}</p>}
        {rules.featuredGame && <p>{t("Featured mode ·")} {displayId(rules.featuredGame)} {displayId(rules.featuredMode)}</p>}
        {rules.communityGoal > 0n && <label className="cup-goal">{t("Community goal ·")} {progress.toLocaleString(currentLanguage())} / {rules.communityGoal.toLocaleString(currentLanguage())} {t("games")} <progress value={Number(progress)} max={Number(rules.communityGoal)} />
        </label>}
      </article>)}
    </div>
  </section>;
}
