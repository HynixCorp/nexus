import { useState } from "react";
import { Link, useParams } from "react-router-dom";
import { ArrowLeft, Globe2, UserPlus } from "lucide-react";
import { auth, servers } from "./api";
import { CopyAddress, Empty, Notice, PhaseBadge, visibilityOptions } from "./components";
import { useAction, useQuery } from "./hooks";
import { ownedServers } from "./owned";
import { Visibility } from "./gen/nexus/v1/common_pb";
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
      <PhaseBadge phase={server.phase} />
    </div>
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
      <Members request={request} members={server.memberUuids} reload={reload} />
      <Domains request={request} hostnames={server.hostnames} reload={reload} />
    </div>
  </>;
}

type OwnerRequest = { id: string; actorUuid: string };

function Members({ request, members, reload }: { request: OwnerRequest; members: string[]; reload: () => void }) {
  const [name, setName] = useState("");
  const [known, setKnown] = useState<Record<string, string>>({});
  const [status, setStatus] = useState("");
  const action = useAction();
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
    <div><h2>Members</h2><p className="muted">Members can join this server when it’s private.</p></div>
    {members.length ? <ul className="member-list">{members.map((member) =>
      <li key={member}><span>{known[member] ?? member}</span><button className="button subtle danger" disabled={action.busy} onClick={() => void action.run(async () => {
        await servers.updateServer({ ...request, removeMemberUuids: [member] });
        setStatus("Member removed.");
        reload();
      })}>Remove</button></li>
    )}</ul> : <p className="muted">No members yet.</p>}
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

function Domains({ request, hostnames, reload }: { request: OwnerRequest; hostnames: string[]; reload: () => void }) {
  const [hostname, setHostname] = useState("");
  const [record, setRecord] = useState<{ hostname: string; target: string; token: string }>();
  const action = useAction();
  return <section className="card form-stack form-card domains">
    <div><h2>Custom domain</h2><p className="muted">Point a domain you own at this server. Plus and Pro include custom domains.</p></div>
    {hostnames.length > 0 && <ul className="hostname-list" aria-label="Active addresses">{hostnames.map((host) => <li key={host}><CopyAddress address={host} /></li>)}</ul>}
    <form className="form-stack" onSubmit={(event) => {
      event.preventDefault();
      void action.run(async () => {
        const name = hostname.trim().toLowerCase().replace(/\.$/, "");
        if (!name) throw new Error("Enter a hostname.");
        const { cnameTarget, verificationToken } = await servers.addCustomDomain({ ...request, hostname: name });
        setRecord({ hostname: name, token: verificationToken, target: cnameTarget });
        reload();
      });
    }}>
      <label>Hostname<input required value={hostname} onChange={(event) => setHostname(event.target.value)} placeholder="minecraft.example.com" autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false} maxLength={239} /></label>
      <div className="actions"><button className="button" disabled={action.busy}><Globe2 size={17} /> Get DNS records</button></div>
    </form>
    <Notice>{action.error}</Notice>
    {record && <div className="dns-records">
      <h3>DNS records for {record.hostname}</h3><p className="muted">Add both records with your DNS provider. The address appears above after verification.</p>
      <dl><div><dt>TXT · <code>_nexus-verify.{record.hostname}</code></dt><dd><CopyAddress address={record.token} /></dd></div>
        <div><dt>CNAME · <code>{record.hostname}</code></dt><dd><CopyAddress address={record.target} /></dd></div></dl>
    </div>}
  </section>;
}
