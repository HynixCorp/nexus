import { useState } from "react";
import { Link } from "react-router-dom";
import { ArrowRight, Box, Gamepad2, Globe2, Radio, Search, Users, Zap } from "lucide-react";
import { matchmaking, playDomain, publicServers } from "./api";
import { CopyAddress, Empty, Notice, ServerCard, games } from "./components";
import { useQuery } from "./hooks";
import { ServerKind } from "./gen/nexus/v1/common_pb";
import valley from "./assets/nexus-valley.webp";

export function Landing() {
  const live = useQuery(async (signal) => {
    const [directory, queue] = await Promise.allSettled([
      publicServers({}, signal), matchmaking.getQueues({}, { signal }),
    ]);
    return {
      online: directory.status === "fulfilled" ? directory.value.reduce((sum, server) => sum + server.onlinePlayers, 0) : undefined,
      queued: queue.status === "fulfilled" ? queue.value.queues.reduce((sum, entry) => sum + entry.playersQueued, 0) : undefined,
    };
  }, [], 20_000);
  const number = (count?: number) => count === undefined ? "—" : count.toLocaleString();
  return <>
    <section className="hero" style={{ backgroundImage: `linear-gradient(90deg, rgba(7,21,16,.94), rgba(7,21,16,.71) 39%, rgba(7,21,16,0) 83%), url(${valley})` }}>
      <div className="hero-content">
        <span className="eyebrow hero-label"><Radio size={16} /> Minecraft Java network</span>
        <h1>Your next world<br />starts here.</h1>
        <p>Make a survival world your own, host a private minigame, or jump into a public match with friends.</p>
        <div className="actions">
          <Link className="button primary" to="/games">Explore games <ArrowRight size={17} aria-hidden="true" /></Link>
          <Link className="button hero-secondary" to="/store">Visit the store</Link>
        </div>
      </div>
      <div className="hero-join"><span>Join in Minecraft</span><CopyAddress address={playDomain} /></div>
    </section>
    <section className="network-strip card" aria-label="Live network activity">
      <div className="network-name"><span className="status-dot" /><span>Network activity</span></div>
      <div><Users size={19} /><strong>{number(live.data?.online)}</strong><span>on public servers</span></div>
      <div><Gamepad2 size={19} /><strong>{number(live.data?.queued)}</strong><span>in queues</span></div>
    </section>
    <section className="feature-section">
      <div className="page-heading"><div><h2>Choose how you play</h2></div></div>
      <div className="card-grid">
        <article className="card feature"><span className="server-icon"><Box size={22} /></span><h3>Survival worlds</h3><p>Build at your own pace. Your world sleeps when it’s empty and wakes when you join.</p><Link to="/servers/new">Start a world <ArrowRight size={16} /></Link></article>
        <article className="card feature"><span className="server-icon violet"><Zap size={22} /></span><h3>Custom matches</h3><p>Choose a minigame template, set the rules and invite your friends.</p><Link to="/servers/new">Host a match <ArrowRight size={16} /></Link></article>
        <article className="card feature"><span className="server-icon blue"><Globe2 size={22} /></span><h3>Community servers</h3><p>Explore worlds and games hosted by players across the Nexus network.</p><Link to="/browse">Explore the network <ArrowRight size={16} /></Link></article>
      </div>
    </section>
  </>;
}

export function Browse() {
  const [typed, setTyped] = useState("");
  const [search, setSearch] = useState("");
  const [game, setGame] = useState("");
  const [visible, setVisible] = useState(12);
  const query = useQuery((signal) => publicServers({
    kinds: [ServerKind.PERSISTENT, ServerKind.CUSTOM_GAME], gameTypes: game ? [game] : [], search,
  }, signal), [search, game], 20_000);
  return <>
    <div className="page-heading"><div><h1>Browse servers</h1><p>Find a public world or a player-hosted match. Copy its address to join in Minecraft Java.</p></div></div>
    <form className="card filter-bar" onSubmit={(event) => { event.preventDefault(); setSearch(typed.trim()); setVisible(12); }}>
      <div className="search-field"><Search size={19} aria-hidden="true" /><input aria-label="Search servers" value={typed} onChange={(event) => setTyped(event.target.value)} placeholder="Search servers" /></div>
      <div><select aria-label="Filter by game" value={game} onChange={(event) => { setGame(event.target.value); setVisible(12); }}><option value="">All games</option><option value="survival">Survival</option>{games.map(([id, name]) => <option key={id} value={id}>{name}</option>)}</select></div>
      <button className="button primary">Search</button>
    </form>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading the server directory…</p>}
    {query.data?.length === 0 && <Empty title="No matching servers"><p>Try a different name or game.</p></Empty>}
    {query.data && <div className="card-grid">{query.data.slice(0, visible).map((server) => <ServerCard key={server.id} server={server} />)}</div>}
    {query.data && query.data.length > visible && <button className="button more" onClick={() => setVisible(visible + 12)}>Show more servers</button>}
  </>;
}
