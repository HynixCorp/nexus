import { useState } from "react";
import { Link } from "react-router-dom";
import { BadgeCheck, Box, Check, Sparkles, Trophy, UserRound, Zap } from "lucide-react";
import { billing, mockMode, players } from "./api";
import { Empty, Notice, games } from "./components";
import { useAction, useQuery } from "./hooks";
import { useSession } from "./session";

const planNames: Record<string, string> = { free: "Free", plus: "Plus", pro: "Pro" };

function titleCase(value: string) {
  return value.replace(/[_.-]/g, " ").replace(/\b\w/g, (character) => character.toUpperCase());
}

export function Profile({ uuid }: { uuid: string }) {
  const { session } = useSession();
  const [game, setGame] = useState("uhc");
  const profile = useQuery(async (signal) => (await players.getProfile({ uuid }, { signal })).profile, [uuid]);
  const stats = useQuery(async (signal) => (await players.getStats({ uuid, gameType: game }, { signal })).stats?.stats ?? [], [uuid, game]);
  const name = profile.data?.name || session?.player?.name || "Minecraft player";
  return <>
    <div className="page-heading"><div><h1>Player profile</h1><p>Your Minecraft identity, hosting plan and game stats.</p></div></div>
    <Notice>{profile.error}</Notice>
    <section className="card profile-card">
      <span className="server-icon"><UserRound size={30} /></span>
      <div><h2>{name}</h2><p className="muted"><BadgeCheck size={16} /> Minecraft Java Edition</p></div>
      {profile.data && <div className="profile-plan"><strong>{planNames[profile.data.plan] ?? profile.data.plan} plan</strong>
        <span>{profile.data.ownedServers} / {profile.data.maxOwnedServers} server slots used</span>
        <Link className="text-link" to="/plans">View plans</Link>
      </div>}
    </section>
    <section className="feature-section">
      <div className="page-heading"><div><h2>Game stats</h2></div><GamePicker game={game} setGame={setGame} /></div>
      <Notice>{stats.error}</Notice>
      {stats.loading && <p role="status">Loading player stats…</p>}
      {stats.data?.length === 0 && <Empty title="No stats recorded"><p>Play a match on Nexus to start tracking your results.</p></Empty>}
      {stats.data && <dl className="card-grid stat-grid">{stats.data.map((entry) => <div className="card stat" key={entry.key}><dt>{titleCase(entry.key)}</dt><dd>{entry.value.toLocaleString()}</dd></div>)}</dl>}
      <Link className="button" to="/leaderboards"><Trophy size={16} /> View leaderboards</Link>
    </section>
  </>;
}

function GamePicker({ game, setGame }: { game: string; setGame: (value: string) => void }) {
  return <label className="filter-label">Game<select value={game} onChange={(event) => setGame(event.target.value)}>{games.map(([id, title]) => <option key={id} value={id}>{title}</option>)}</select></label>;
}

export function Leaderboards() {
  const [game, setGame] = useState("uhc");
  const [stat, setStat] = useState("wins");
  const query = useQuery(async (signal) => (await players.leaderboard({ gameType: game, statKey: stat, limit: 50 }, { signal })).entries, [game, stat]);
  return <>
    <div className="page-heading"><div><h1>Leaderboards</h1><p>See how players rank across Nexus minigames.</p></div></div>
    <div className="card filter-bar leaderboard-filter">
      <GamePicker game={game} setGame={setGame} />
      <label className="filter-label">Stat<select value={stat} onChange={(event) => setStat(event.target.value)}>{["wins", "kills", "deaths", "matches"].map((key) => <option key={key} value={key}>{titleCase(key)}</option>)}</select></label>
    </div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading rankings…</p>}
    {query.data?.length === 0 && <Empty title="No scores yet" />}
    {!!query.data?.length && <div className="card table-wrap"><table>
      <caption className="sr-only">{titleCase(stat)} rankings</caption>
      <thead><tr><th scope="col">Rank</th><th scope="col">Player</th><th scope="col">{titleCase(stat)}</th></tr></thead>
      <tbody>{query.data.map((entry) => <tr key={entry.rank}><td><span className={entry.rank === 1 ? "top-rank" : "rank"}>#{entry.rank}</span></td><th scope="row">{entry.player?.name || entry.player?.uuid || "Unknown player"}</th><td>{entry.value.toLocaleString()}</td></tr>)}</tbody>
    </table></div>}
  </>;
}

const plans = [
  { id: "free", name: "Free", icon: Box, copy: "A world to call your own.", slots: "1 server", memory: "2 GiB RAM per server", domains: "Nexus server address" },
  { id: "plus", name: "Plus", icon: Zap, copy: "More room for worlds and friends.", slots: "3 servers", memory: "4 GiB RAM per server", domains: "3 custom domains" },
  { id: "pro", name: "Pro", icon: Sparkles, copy: "For communities that host regularly.", slots: "10 servers", memory: "8 GiB RAM per server", domains: "10 custom domains" },
];

export function Plans() {
  const { session } = useSession();
  const action = useAction();
  const status = useQuery((signal) => billing.getBillingStatus({}, { signal }), []);
  const uuid = session?.player?.uuid;
  const profile = useQuery(async (signal) => {
    if (uuid) return (await players.getProfile({ uuid }, { signal })).profile;
  }, [uuid], 5000);
  const result = new URLSearchParams(window.location.search).get("checkout");
  const current = profile.data?.plan || (!uuid ? "" : undefined);

  function checkout(plan: string) {
    return action.run(async () => {
      const response = await billing.createCheckout({ plan });
      if (!response.checkoutUrl) throw new Error("Checkout could not start.");
      window.location.assign(response.checkoutUrl);
    });
  }

  return <>
    <div className="page-heading"><div><h1>Hosting plans</h1><p>Every plan includes persistent worlds that wake when players join.</p></div></div>
    {result === "complete" && <p className="checkout-message" role="status">{mockMode ? "Demo checkout complete." : "Checkout complete. Your plan will update after Stripe confirms your subscription."}</p>}
    {result === "canceled" && <p role="status" className="checkout-message">Checkout canceled. Your current plan is still active.</p>}
    <Notice>{action.error || status.error || profile.error}</Notice>
    <div className="card-grid plan-grid">
      {plans.map(({ id, name, icon: Icon, copy, slots, memory, domains }) => <article key={id} className={`card plan-card ${id === "plus" ? "featured" : ""}`}>
        <div className="server-top"><span className="server-icon"><Icon size={22} /></span>{current === id && <span className="phase online">Current plan</span>}</div>
        <div><h2>{name}</h2><p className="muted">{copy}</p></div>
        <ul>{[slots, memory, domains].map((feature) => <li key={feature}><Check size={17} />{feature}</li>)}</ul>
        {id === "free" ? <Link className="button full" to="/servers/new">Create a server</Link>
          : uuid ? <button className={`button full ${id === "plus" ? "primary" : ""}`} disabled={!status.data?.enabled || action.busy}
              onClick={() => void checkout(current === id ? "manage" : id)}>{current === id ? "Manage billing" : `Choose ${name}`}</button>
          : <Link className="button full" to="/login" state={{ from: "/plans" }}>Sign in to choose {name}</Link>}
      </article>)}
    </div>
    {status.data?.enabled === false && <p className="muted">Paid checkout is currently unavailable.</p>}
  </>;
}
