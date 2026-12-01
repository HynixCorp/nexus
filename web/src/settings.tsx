import { useEffect, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { ArrowLeft, BadgeCheck, Clock, Flag, Globe2, PauseCircle, RefreshCw, ShieldCheck, UserPlus } from "lucide-react";
import { auth, playDomain, servers } from "./api";
import { CopyAddress, Empty, Notice, PlanPauseNote, ServerStatus, visibilityOptions } from "./components";
import {
  claimState, domainLeaseHours, isOverQuota, leaseRemaining, normalizeHostname, timestampMillis,
  type ClaimState, type PendingClaim,
} from "./hosting";
import { useAction, useQuery } from "./hooks";
import { ownedServers } from "./owned";
import { ServerKind, Visibility } from "./gen/nexus/v1/common_pb";
import { type Server } from "./gen/nexus/v1/server_pb";

export function ServerSettings({ uuid }: { uuid: string }) {
  const { id = "" } = useParams();
  const query = useQuery(async (signal) => (await ownedServers(uuid, signal)).find((server) => server.id === id), [id, uuid], 8000);
  return <>
    <Link className="back-link" to="/servers"><ArrowLeft size={16} /> My servers</Link>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading server settings…</p>}
    {!query.loading && !query.data && !query.error && <Empty title="Server unavailable"><p>It may have been deleted or may belong to another player.</p></Empty>}
    {query.data && <Settings key={query.data.id} server={query.data} uuid={uuid} reload={query.reload} />}
  </>;
}

function Settings({ server, uuid, reload }: { server: Server; uuid: string; reload: () => void }) {
  const [motd, setMotd] = useState(server.motd);
  const [visibility, setVisibility] = useState<Visibility>(server.visibility || Visibility.PRIVATE);
  const [saved, setSaved] = useState(false);
  const action = useAction();
  const request = { id: server.id, actorUuid: uuid };
  return <>
    <div className="page-heading">
      <div><h1>{server.displayName}</h1><p>Server settings</p></div>
      <ServerStatus server={server} />
    </div>
    {isOverQuota(server.tags) && <PlanPauseNote owner />}
    <div className="settings-grid">
      <form className="card form-stack form-card" onSubmit={(event) => {
        event.preventDefault();
        void action.run(async () => {
          setSaved(false);
          await servers.updateServer({ ...request, visibility, motd });
          setSaved(true);
          reload();
        });
      }}>
        <h2>General</h2>
        <label>Visibility<select value={visibility} onChange={(event) => { setVisibility(Number(event.target.value) as Visibility); setSaved(false); }}>
          {visibilityOptions.map(([id, name]) => <option key={id} value={id}>{name}</option>)}
        </select></label>
        <label>Message of the day <small>Shown in the Minecraft server list. Supports MiniMessage.</small>
          <textarea rows={3} maxLength={1024} value={motd} onChange={(event) => { setMotd(event.target.value); setSaved(false); }} />
        </label>
        <Notice>{action.error}</Notice>
        <div className="actions"><button className="button primary" disabled={action.busy}>Save settings</button>{saved && <span role="status" className="success">Settings saved.</span>}</div>
      </form>
      <Members request={request} server={server} reload={reload} />
      <Domains request={request} server={server} reload={reload} />
    </div>
  </>;
}

type OwnerRequest = { id: string; actorUuid: string };

function Members({ request, server, reload }: { request: OwnerRequest; server: Server; reload: () => void }) {
  const [name, setName] = useState("");
  const [known, setKnown] = useState<Record<string, string>>({});
  const [status, setStatus] = useState("");
  const action = useAction();
  const members = server.memberUuids;
  // Only persistent worlds have admins: members the owner lets manage visibility, MOTD and sleep.
  const delegates = server.kind === ServerKind.PERSISTENT;
  async function update(remove: boolean) {
    const { player } = await auth.resolveMinecraftPlayer({ name: name.trim() });
    if (!player) throw new Error("Minecraft player not found.");
    await servers.updateServer({ ...request, ...(remove ? { removeMemberUuids: [player.uuid] } : { addMemberUuids: [player.uuid] }) });
    setKnown((previous) => ({ ...previous, [player.uuid]: player.name }));
    setName("");
    setStatus(remove ? `Removed ${player.name}.` : `Added ${player.name}.`);
    reload();
  }
  return <section className="card form-stack form-card">
    <div><h2>Members</h2><p className="muted">Members can join this server when it’s private.{delegates && " Admins can also change its visibility and MOTD and put it to sleep."}</p></div>
    {members.length ? <ul className="member-list">{members.map((member) => {
      const admin = delegates && server.adminMemberUuids.includes(member);
      return <li key={member}>
        <span>{known[member] ?? member}{admin && <span className="role-chip"><ShieldCheck size={13} aria-hidden="true" />Admin</span>}</span>
        <span className="actions">
          {delegates && <button className="button subtle" disabled={action.busy} onClick={() => void action.run(async () => {
            await servers.updateServer({ ...request, ...(admin ? { removeAdminMemberUuids: [member] } : { addAdminMemberUuids: [member] }) });
            setStatus(admin ? "Admin role removed." : "Member promoted to admin.");
            reload();
          })}>{admin ? "Remove admin" : "Make admin"}</button>}
          <button className="button subtle danger" disabled={action.busy} onClick={() => void action.run(async () => {
            await servers.updateServer({ ...request, removeMemberUuids: [member] });
            setStatus("Member removed.");
            reload();
          })}>Remove</button>
        </span>
      </li>;
    })}</ul> : <p className="muted">No members yet.</p>}
    <form className="form-stack" onSubmit={(event) => {
      event.preventDefault();
      const submitter = (event.nativeEvent as SubmitEvent).submitter as HTMLButtonElement | null;
      void action.run(() => update(submitter?.value === "remove"));
    }}>
      <label>Minecraft name<input required value={name} maxLength={16} autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false} placeholder="Player name" onChange={(event) => setName(event.target.value)} /></label>
      <div className="actions">
        <button className="button" disabled={action.busy}><UserPlus size={16} /> Add member</button>
        {members.length > 0 && <button value="remove" className="button subtle" disabled={action.busy}>Remove by name</button>}
      </div>
    </form>
    <Notice>{action.error}</Notice>
    <span className="success" role="status">{status}</span>
  </section>;
}

/** The server's reserved hostnames that do not route yet, as the control plane reports them to the owner. */
function pendingClaims(server: Server): PendingClaim[] {
  return server.pendingDomains.map((domain) => ({
    hostname: domain.hostname, token: domain.verificationToken, target: domain.cnameTarget,
    leaseUntil: timestampMillis(domain.leaseExpiresAt), challenge: domain.challenge,
    planBlocked: domain.planBlocked, verified: domain.verified,
  }));
}

const claimLabels: Record<ClaimState, string> = {
  pending: "Waiting for DNS", challenge: "Challenging another server", paused: "Paused by plan", expired: "Lease expired",
};

const claimHelp: Record<ClaimState, string> = {
  pending: "Add both records with your DNS provider. The domain moves to the verified list once DNS shows them.",
  challenge: "Another server holds this hostname. It moves to this server once its DNS shows both records below.",
  paused: "This domain is verified but beyond your plan’s custom-domain limit, so it does not route. Upgrade your plan to resume it.",
  expired: "This claim is no longer held. Renew it to get the hostname back, then add both records.",
};

function Domains({ request, server, reload }: { request: OwnerRequest; server: Server; reload: () => void }) {
  const [hostname, setHostname] = useState("");
  const [now, setNow] = useState(Date.now);
  const [status, setStatus] = useState("");
  const action = useAction();
  const dedicated = server.hostnames.find((host) => host === `${server.slug}.${playDomain}`) ?? server.hostnames[0];
  const claims = pendingClaims(server);

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 30_000);
    return () => clearInterval(timer);
  }, []);

  function claim(name: string) {
    return action.run(async () => {
      if (!name) throw new Error("Enter a hostname.");
      const reply = await servers.addCustomDomain({ ...request, hostname: name });
      const requested = Date.now();
      setNow(requested);
      const leaseUntil = timestampMillis(reply.leaseExpiresAt);
      if (!leaseUntil) {
        setStatus(server.hostnames.includes(name)
          ? `${name} is verified and routes to this server.`
          : `${name} is verified but paused by your plan’s custom-domain limit.`);
      } else {
        const held = leaseRemaining({ hostname: name, token: "", target: "", leaseUntil, challenge: false, planBlocked: false, verified: false }, requested);
        setStatus(reply.challenge
          ? `Another server holds ${name}. Your challenge is held for ${held}: add the DNS records below to take it over.`
          : `${name} is held for ${held}. Add the DNS records below.`);
      }
      setHostname("");
      reload();
    });
  }

  return <section className="card form-stack form-card domains">
    <div><h2>Custom domains</h2><p className="muted">Point a domain you own at this server. Plus and Pro include custom domains.</p></div>
    {server.hostnames.length > 0 && <ul className="hostname-list" aria-label="Active addresses">{server.hostnames.map((host) =>
      <li key={host}><span className={`domain-state ${host === dedicated ? "" : "verified"}`}>{host === dedicated
        ? "Nexus address" : <><BadgeCheck size={15} aria-hidden="true" />Verified domain</>}</span><CopyAddress address={host} /></li>)}</ul>}
    <form className="form-stack" onSubmit={(event) => { event.preventDefault(); void claim(normalizeHostname(hostname)); }}>
      <label>Hostname<input required value={hostname} onChange={(event) => setHostname(event.target.value)} placeholder="minecraft.example.com" autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false} maxLength={239} /></label>
      <div className="actions"><button className="button" disabled={action.busy}><Globe2 size={17} /> Get DNS records</button></div>
    </form>
    <Notice>{action.error}</Notice>
    <span className="success" role="status">{status}</span>
    {claims.map((entry) => {
      const state = claimState(entry, now);
      const Icon = state === "paused" ? PauseCircle : state === "challenge" ? Flag : Clock;
      const lease = entry.leaseUntil > 0 && state !== "expired" ? ` · held for ${leaseRemaining(entry, now)}` : "";
      return <div className="dns-records" key={`${entry.hostname}:${entry.challenge}`}>
        <div className="split-header">
          <h3>{entry.hostname}</h3>
          <span className={`domain-state ${state === "pending" || state === "challenge" ? "pending" : "expired"}`}><Icon size={15} aria-hidden="true" />
            {claimLabels[state]}{lease}</span>
        </div>
        <p className="muted">{claimHelp[state]}</p>
        {state !== "paused" && <>
          <dl><div><dt>TXT · <code>_nexus-verify.{entry.hostname}</code></dt><dd><CopyAddress address={entry.token} /></dd></div>
            <div><dt>CNAME · <code>{entry.hostname}</code></dt><dd><CopyAddress address={entry.target} /></dd></div></dl>
          <div className="actions">
            <button className="button" disabled={action.busy} onClick={() => void claim(entry.hostname)}><RefreshCw size={15} /> Renew lease</button>
          </div>
        </>}
      </div>;
    })}
    <details className="domain-rules">
      <summary>How custom domains are claimed</summary>
      <ul>
        <li>An unverified claim holds a hostname for {domainLeaseHours} hours. Renewing returns the same records and restarts the lease. An expired claim is released.</li>
        <li>If another server already holds the hostname, your records are a challenge. The hostname goes to the server its DNS points to, so a proven challenge replaces the earlier holder.</li>
        <li>Verified domains are rechecked every 6 hours. A domain whose CNAME no longer names this server goes back to an unverified claim.</li>
        <li>Domains beyond your plan’s limit stay reserved but stop routing until the plan covers them again.</li>
      </ul>
    </details>
  </section>;
}
