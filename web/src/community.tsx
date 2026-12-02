import { useState } from "react";
import { Link, useLocation, useNavigate, useParams } from "react-router-dom";
import { ArrowRight, Blocks, Castle, CircleHelp, Crosshair, Flame, Gamepad2, Mountain, Shield, Sparkles, Swords, Trophy, UserRound } from "lucide-react";
import { Code, ConnectError } from "@connectrpc/connect";
import { playDomain, progression, social } from "./api";
import { CopyAddress, Empty, Notice } from "./components";
import { gameCatalog, gameName } from "./games";
import { ProgressionMetric, ProgressionPeriod } from "./gen/nexus/v1/progression_pb";
import { useQuery } from "./hooks";
import { usePageMetadata } from "./page-meta";
import { useSession } from "./session";
import { displayLabel } from "./store-model";

const gameIcons = { uhc: Mountain, meetup: Swords, hungergames: Flame, skywars: Sparkles, fightclub: Trophy, bedwars: Castle,
  duels: Swords, bridge: Crosshair, buildbattle: Blocks, murdermystery: CircleHelp, tntgames: Flame, arcade: Gamepad2 };

function playerPath(uuid: string) {
  return `/players/${encodeURIComponent(uuid)}`;
}

export function GamesCatalogue() {
  return <>
    <div className="page-heading"><div><h1>Minecraft games</h1><p>Join Nexus in Minecraft Java to find your next match.</p></div><CopyAddress address={playDomain} /></div>
    <div className="card-grid">{gameCatalog.map(({ id, name, pitch }) => {
      const Icon = gameIcons[id];
      return <article className="card feature" key={id}><span className="server-icon"><Icon size={23} aria-hidden="true" /></span>
        <h2>{name}</h2><p>{pitch}</p><Link to={`/leaderboards/${id}`}>View leaderboard <ArrowRight size={16} aria-hidden="true" /></Link></article>;
    })}</div>
  </>;
}

const periods = [
  [ProgressionPeriod.DAILY, "Today"], [ProgressionPeriod.WEEKLY, "This week"], [ProgressionPeriod.MONTHLY, "This month"],
  [ProgressionPeriod.SEASON, "This season"], [ProgressionPeriod.ALL_TIME, "All time"],
] as const;

export function GameLeaderboards() {
  const { game: routeGame } = useParams();
  const navigate = useNavigate();
  const { session } = useSession();
  const game = routeGame || "uhc";
  const known = gameCatalog.some(({ id }) => id === game);
  const [period, setPeriod] = useState(ProgressionPeriod.ALL_TIME);
  const [stat, setStat] = useState("wins");
  const query = useQuery((signal) => known ? progression.getProgressionLeaderboard({
    period, metric: ProgressionMetric.STAT, gameType: game, statKey: stat, limit: 50,
  }, { signal }) : Promise.resolve(undefined), [game, stat, period, session?.player?.uuid]);
  if (!known) return <Empty title="Game unavailable"><Link className="button" to="/games">Browse games</Link></Empty>;
  return <>
    <div className="page-heading"><div><h1>{routeGame ? `${gameName(game)} leaderboard` : "Game leaderboards"}</h1><p>Compare public match stats across Nexus. Periods use UTC.</p></div></div>
    <div className="card filter-bar">
      <label className="filter-label">Game<select value={game} onChange={(event) => navigate(`/leaderboards/${event.target.value}`)}>{gameCatalog.map(({ id, name }) => <option key={id} value={id}>{name}</option>)}</select></label>
      <label className="filter-label">Stat<select value={stat} onChange={(event) => setStat(event.target.value)}>{["wins", "kills", "deaths", "games_played"].map((key) => <option key={key} value={key}>{displayLabel(key)}</option>)}</select></label>
      <label className="filter-label">Period<select value={period} onChange={(event) => setPeriod(Number(event.target.value) as ProgressionPeriod)}>{periods.map(([value, label]) => <option key={value} value={value}>{label}</option>)}</select></label>
    </div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading rankings…</p>}
    {query.data?.myRank && <p className="checkout-message">Your rank · #{query.data.myRank.rank.toLocaleString()} · {query.data.myRank.value.toLocaleString()} {displayLabel(stat).toLowerCase()}</p>}
    {query.data?.entries.length === 0 && <Empty title="No scores for this period" />}
    {!!query.data?.entries.length && <div className="card table-wrap"><table>
      <caption className="sr-only">{gameName(game)} {displayLabel(stat).toLowerCase()} rankings</caption>
      <thead><tr><th scope="col">Rank</th><th scope="col">Player</th><th scope="col">{displayLabel(stat)}</th></tr></thead>
      <tbody>{query.data.entries.map((entry) => <tr key={entry.rank.toString()}><td className="rank">#{entry.rank.toLocaleString()}</td>
        <th scope="row">{entry.player?.uuid ? <Link className="text-link" to={playerPath(entry.player.uuid)}>{entry.player.name || "Player profile"}</Link> : entry.player?.name || "Player"}</th>
        <td>{entry.value.toLocaleString()}</td></tr>)}</tbody>
    </table></div>}
  </>;
}

export function PublicProfile() {
  const { uuid = "" } = useParams();
  const { session } = useSession();
  const viewer = session?.player?.uuid;
  const own = uuid === viewer;
  const query = useQuery(async (signal) => (await progression.getProgressionProfile({ playerUuid: uuid }, { signal })).profile, [uuid, viewer]);
  const profile = query.data;
  const isPublic = profile && !profile.private;
  const guild = useQuery(async (signal) => isPublic ? (await social.getGuildTags({ playerUuids: [uuid] }, { signal })).tags.find((tag) => tag.playerUuid === uuid) : undefined, [uuid, isPublic]);
  const [game, setGame] = useState("");
  const [seasonal, setSeasonal] = useState(false);
  const match = profile?.games.find((entry) => entry.gameType === game) ?? profile?.games[0];
  const stats = match ? Object.entries(seasonal ? match.season : match.lifetime).sort(([a], [b]) => a.localeCompare(b)) : [];
  usePageMetadata(isPublic && profile.player?.name ? {
    title: `${profile.player.name}’s player profile`, description: `See ${profile.player.name}’s game stats, level and ranked badges on Nexus.`, indexable: true,
  } : undefined);

  if (query.loading) return <p role="status">Loading player profile…</p>;
  if (!profile || (!isPublic && !own)) return <><Notice>{query.error}</Notice><Empty title="Player profile unavailable" /></>;
  return <>
    <section className="card profile-card">
      <span className="server-icon"><UserRound size={29} aria-hidden="true" /></span>
      <div><h1>{profile.player?.name || "Player profile"}</h1>
        <p className="muted">{profile.level ? `Network level ${profile.level.level}` : "Minecraft Java player"}{profile.private && " · Private profile"}</p></div>
      {guild.data && <Link className="button" to={`/guilds/${encodeURIComponent(guild.data.guildId)}`}><Shield size={17} aria-hidden="true" /> {guild.data.tag}</Link>}
    </section>
    {!!profile.ranks.length && <section className="feature-section"><div className="page-heading"><h2>Ranked badges</h2></div><div className="card-grid">
      {profile.ranks.map((rank) => <article key={`${rank.gameType}/${rank.mode}/${rank.seasonId}`} className="card feature">
        <span className="server-icon violet"><Trophy size={22} aria-hidden="true" /></span><h3>{rank.division || "Placement"} · {gameName(rank.gameType)}</h3>
        <p>{displayLabel(rank.mode)} · {rank.rating.toLocaleString()} rating</p>
      </article>)}
    </div></section>}
    <section className="feature-section">
      <div className="page-heading"><h2>Game stats</h2>
        {match && <div className="actions">
          <label className="filter-label">Game<select value={match.gameType} onChange={(event) => setGame(event.target.value)}>{profile.games.map(({ gameType }) => <option key={gameType} value={gameType}>{gameName(gameType)}</option>)}</select></label>
          <label className="filter-label">Period<select value={seasonal ? "season" : "lifetime"} onChange={(event) => setSeasonal(event.target.value === "season")}><option value="lifetime">Lifetime</option><option value="season">Current season</option></select></label>
        </div>}
      </div>
      {stats.length ? <dl className="card-grid stat-grid">{stats.map(([key, value]) => <div className="card stat" key={key}><dt>{displayLabel(key)}</dt><dd>{value.toLocaleString()}</dd></div>)}</dl>
        : <Empty title="No stats for this period" />}
    </section>
  </>;
}

export function Guilds() {
  const { id } = useParams();
  const location = useLocation();
  const { session } = useSession();
  const query = useQuery(async (signal) => {
    try {
      return (await social.getGuildLeaderboard({ limit: 100 }, { signal })).entries;
    } catch (error) {
      if (!session?.player && error instanceof ConnectError && error.code === Code.Unauthenticated) return;
      throw error;
    }
  }, [session?.player?.uuid]);
  const guild = query.data?.find((entry) => entry.guildId === id);
  usePageMetadata(guild ? { title: guild.name, description: `See the level and standings for [${guild.tag}] ${guild.name} on Nexus.`, indexable: true } : undefined);
  return <>
    <div className="page-heading"><div><h1>{guild?.name || (id ? "Guild profile" : "Guilds")}</h1><p>{guild ? `[${guild.tag}] · Guild level ${guild.level}` : "Find communities in the Nexus guild standings."}</p></div>
      {id && <Link className="button" to="/guilds">All guilds</Link>}</div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading guilds…</p>}
    {!query.loading && !query.data && !query.error && <Empty title="Sign in to see guild standings">
      <Link className="button" to="/login" state={{ from: location.pathname }}>Sign in</Link>
    </Empty>}
    {id ? guild ? <dl className="card-grid stat-grid">
      <div className="card stat"><dt>Leaderboard rank</dt><dd>#{guild.rank.toLocaleString()}</dd></div>
      <div className="card stat"><dt>Guild XP</dt><dd>{guild.xp.toLocaleString()}</dd></div>
      <div className="card stat"><dt>Guild level</dt><dd>{guild.level.toLocaleString()}</dd></div>
    </dl> : query.data && <Empty title="This guild has no public standings" /> : <>
      {query.data?.length === 0 && <Empty title="No ranked guilds yet" />}
      {!!query.data?.length && <div className="card table-wrap"><table>
        <caption className="sr-only">Guild leaderboard</caption>
        <thead><tr><th scope="col">Rank</th><th scope="col">Guild</th><th scope="col">Level</th><th scope="col">XP</th></tr></thead>
        <tbody>{query.data.map((entry) => <tr key={entry.guildId}><td>#{entry.rank}</td>
          <th scope="row"><Link className="text-link" to={`/guilds/${encodeURIComponent(entry.guildId)}`}>[{entry.tag}] {entry.name}</Link></th>
          <td>{entry.level.toLocaleString()}</td><td>{entry.xp.toLocaleString()}</td></tr>)}</tbody>
      </table></div>}
    </>}
  </>;
}
