import { useEffect, useRef, useState } from "react";
import { Link, NavLink, useParams } from "react-router-dom";
import { Archive, ArrowLeft, Package, Terminal, Upload } from "lucide-react";
import { hosting } from "./api";
import { ConfirmDialog, Notice } from "./components";
import { HostingJobPhase, HostingSnapshotAction, type GetHostingResponse, type HostingJob, type HostedPlugin, type HostingSnapshot, type BeginHostingUploadResponse } from "./gen/nexus/v1/hosting_pb";
import { errorText, useAction, useQuery } from "./hooks";
import { useLanguage } from "./language";
import "./hosting-world.css";

const tabs = [
  { id: "plugins", label: "Plugins", icon: Package },
  { id: "console", label: "Console", icon: Terminal },
  { id: "backups", label: "Backups", icon: Archive },
  { id: "upload", label: "World import", icon: Upload },
];

export function worldHostingPath(id: string, tab = "plugins") {
  return `/servers/${encodeURIComponent(id)}/hosting/${tab}`;
}

export function WorldHosting() {
  const { t } = useLanguage();
  const { id = "", tab } = useParams();
  const query = useQuery((signal) => hosting.getHosting({ id }, { signal }), [id], 4000);
  const world = query.error ? undefined : query.data;
  const visibleTabs = tabs.filter((entry) => world?.owner || entry.id === "console");
  const page = visibleTabs.find((entry) => entry.id === tab)?.id ?? (world?.owner ? "plugins" : "console");

  return <>
    <Link className="back-link" to={world?.owner ? `/servers/${encodeURIComponent(id)}` : "/servers"}><ArrowLeft size={16} /> {t(world?.owner ? "Server settings" : "My servers")}</Link>
    <div className="page-heading"><div><h1>{world?.name || t("World hosting")}</h1><p>{t("World hosting")}</p></div></div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">{t("Loading hosting tools…")}</p>}
    {world && <>
      <nav className="actions hosting-tabs" aria-label={t("Hosting tools")}>{visibleTabs.map(({ id: tabID, label, icon: Icon }) =>
        <NavLink key={tabID} className="button subtle" to={worldHostingPath(id, tabID)}><Icon size={16} />{t(label)}</NavLink>,
      )}</nav>
      <JobStatus job={world.job} />
      {page === "plugins" && <Marketplace key={id} id={id} world={world} reload={query.reload} />}
      {page === "console" && <Console key={id} id={id} world={world} />}
      {page === "backups" && <Backups key={id} id={id} world={world} reload={query.reload} />}
      {page === "upload" && <WorldUpload key={id} id={id} world={world} reload={query.reload} />}
    </>}
  </>;
}

function pending(job?: HostingJob) {
  return job !== undefined && job.phase >= HostingJobPhase.STOPPING && job.phase <= HostingJobPhase.STARTING;
}

function JobStatus({ job }: { job?: HostingJob }) {
  const { t } = useLanguage();
  if (!job) return null;
  const message = {
    [HostingJobPhase.STOPPING]: "Saving and stopping the world",
    [HostingJobPhase.PREPARING]: "Preparing the restore point",
    [HostingJobPhase.STARTING]: "Starting the world",
    [HostingJobPhase.COMPLETE]: "World operation complete",
    [HostingJobPhase.FAILED]: "World operation failed",
    [HostingJobPhase.UNSPECIFIED]: "",
  }[job.phase];
  return <p className="card hosting-job" role="status">{t(message)}{job.error && <> · {job.error}</>}</p>;
}

function Marketplace({ id, world, reload }: { id: string; world: GetHostingResponse; reload: () => void }) {
  const { t } = useLanguage();
  const selected = world.plugins.filter((plugin) => plugin.desiredVersion).length;
  const slots = world.limits?.pluginSlots ?? 0;
  return <section className="card form-stack form-card">
    <h2>{t("Curated plugins")}</h2>
    <p className="muted">{selected} / {slots} {t("plugin slots used. Changes apply the next time the world starts.")}</p>
    {world.plugins.length === 0 && <p>{t("No plugins are available for this world.")}</p>}
    <ul className="hosting-list">{world.plugins.map((plugin) =>
      <Plugin key={plugin.id} id={id} plugin={plugin} hasSlot={selected < slots} reload={reload} />,
    )}</ul>
  </section>;
}

function Plugin({ id, plugin, hasSlot, reload }: { id: string; plugin: HostedPlugin; hasSlot: boolean; reload: () => void }) {
  const { t } = useLanguage();
  const action = useAction();
  const [version, setVersion] = useState(plugin.releases[0]?.version ?? "");
  const pendingRestart = plugin.desiredVersion !== plugin.activeVersion;
  function select(next: string) {
    void action.run(async () => {
      await hosting.setHostedPlugin({ id, pluginId: plugin.id, version: next });
      reload();
    });
  }
  return <li className="form-stack">
    <div><h3>{plugin.name}</h3><p className="muted">{plugin.compatibility} · {t("Plan")} {plugin.minimumPlan}</p></div>
    {(pendingRestart || plugin.activeVersion) && <p role="status">
      {plugin.activeVersion && <>{t("Last boot")} {plugin.activeVersion}. </>}
      {pendingRestart && (plugin.desiredVersion ? `${t("Pending release")} ${plugin.desiredVersion}` : t("Pending removal"))}
    </p>}
    {!plugin.available && <p className="muted">{t("This plugin requires a compatible template and hosting plan.")}</p>}
    <div className="actions">
      <label>{t("Release")} <select value={version} onChange={(event) => setVersion(event.target.value)}>
        {plugin.releases.map((release) => <option key={release.version}>{release.version}</option>)}
      </select></label>
      <button className="button" disabled={action.busy || !plugin.available || !version || version === plugin.desiredVersion || (!plugin.desiredVersion && !hasSlot)}
        onClick={() => select(version)}>{t(plugin.desiredVersion ? "Change release" : "Install")}</button>
      {plugin.desiredVersion && <button className="button subtle" disabled={action.busy} onClick={() => select("")}>{t("Remove")}</button>}
    </div>
    <Notice>{action.error || (pendingRestart && plugin.error)}</Notice>
  </li>;
}

function Console({ id, world }: { id: string; world: GetHostingResponse }) {
  const { t } = useLanguage();
  const [command, setCommand] = useState("");
  const [lines, setLines] = useState<string[]>([]);
  const [problem, setProblem] = useState("");
  const [sent, setSent] = useState(false);
  const action = useAction();
  const online = world.consoleOnline;
  useEffect(() => {
    setLines([]);
    setProblem("");
    if (!online) return;
    const controller = new AbortController();
    let cursor = "";
    let timer: ReturnType<typeof setTimeout>;
    async function tail() {
      try {
        const reply = await hosting.getHostingConsole({ id, cursor }, { signal: controller.signal });
        if (controller.signal.aborted) return;
        const newRuntime = cursor.split(":")[0] !== reply.cursor.split(":")[0];
        cursor = reply.cursor;
        setLines((current) => [...(newRuntime ? [] : current), ...reply.lines].slice(-160));
        setProblem("");
      } catch (cause) {
        if (controller.signal.aborted) return;
        cursor = "";
        setLines([]);
        setProblem(errorText(cause));
      } finally {
        if (!controller.signal.aborted) timer = setTimeout(tail, 2000);
      }
    }
    void tail();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [id, online]);

  return <section className="card form-stack form-card">
    <h2>{t("Live console")}</h2>
    {!world.limits?.console && <p className="muted">{t("The owner’s plan does not include console access.")}</p>}
    {world.limits?.console && !online && <p className="muted">{t("The console is available while the world is ready.")}</p>}
    {online && <>
      <pre className="hosting-log" tabIndex={0} aria-label={t("Recent redacted Paper logs")}>{lines.join("\n") || t("Waiting for logs…")}</pre>
      <form className="form-stack" onSubmit={(event) => {
        event.preventDefault();
        void action.run(async () => {
          setSent(false);
          await hosting.runHostingCommand({ id, command: command.trim() });
          setCommand("");
          setSent(true);
        });
      }}>
        <label>{t("Command")} <small>{world.consoleCommands.join(", ")}</small>
          <input value={command} required maxLength={128} placeholder="list" autoComplete="off" onChange={(event) => { setCommand(event.target.value); setSent(false); }} />
        </label>
        <div className="actions"><button className="button primary" disabled={action.busy}>{t("Send command")}</button>{sent && <span role="status">{t("Command sent.")}</span>}</div>
      </form>
      <Notice>{action.error || problem}</Notice>
    </>}
  </section>;
}

function Backups({ id, world, reload }: { id: string; world: GetHostingResponse; reload: () => void }) {
  const { t } = useLanguage();
  const query = useQuery((signal) => hosting.listHostingSnapshots({ id }, { signal }), [id, world.job?.phase], 8000);
  const action = useAction();
  const [download, setDownload] = useState<{ id: string; url: string }>();
  const points = query.data?.snapshots.filter((snapshot) => snapshot.restorePoint && !snapshot.rollback).length ?? 0;
  const maxPoints = world.limits?.restorePoints ?? 0;
  function change(kind: HostingSnapshotAction, snapshotId = "") {
    void action.run(async () => {
      await hosting.changeHostingSnapshot({ id, action: kind, snapshotId });
      query.reload();
      reload();
    });
  }
  function getDownload(snapshot: HostingSnapshot) {
    void action.run(async () => {
      setDownload(undefined);
      const result = await hosting.downloadHostingSnapshot({ id, snapshotId: snapshot.id });
      setDownload({ id: snapshot.id, url: result.url });
    });
  }
  const busy = action.busy || pending(world.job);
  return <section className="card form-stack form-card">
    <h2>{t("Backups and restore points")}</h2>
    <p className="muted">{points} / {maxPoints} {t("manual restore points used")}</p>
    <div className="actions">
      <ConfirmDialog label={t("Create restore point")} title={t("Create a restore point?")} disabled={busy || points >= maxPoints || !query.data}
        onConfirm={() => change(HostingSnapshotAction.CREATE_POINT)}>
        <p>{t("If the world is running, it will save, briefly stop and start again.")}</p>
      </ConfirmDialog>
    </div>
    <Notice>{query.error || action.error}</Notice>
    {query.loading && <p role="status">{t("Loading backups…")}</p>}
    {query.data?.snapshots.length === 0 && <p>{t("The world has no backups yet.")}</p>}
    <ul className="hosting-list">{query.data?.snapshots.map((snapshot) => {
      const time = snapshot.createdAt ? new Date(Number(snapshot.createdAt.seconds) * 1000).toLocaleString() : "";
      return <li key={snapshot.id} className="form-stack">
        <div><strong>{t(snapshot.rollback ? "Previous world" : snapshot.restorePoint ? "Manual restore point" : "Automatic snapshot")}</strong>
          <p className="muted">{time}{snapshot.sizeBytes > 0n && <> · {sizeLabel(snapshot.sizeBytes)}</>}</p></div>
        <div className="actions">
          {download?.id === snapshot.id
            ? <a className="button" href={download.url} referrerPolicy="no-referrer" onClick={() => setDownload(undefined)}>{t("Download archive (expires in 5 min)")}</a>
            : <button className="button subtle" disabled={action.busy} onClick={() => getDownload(snapshot)}>{t("Get download link")}</button>}
          <ConfirmDialog label={t("Restore")} title={t("Restore this snapshot?")} disabled={busy || !snapshot.restorable}
            onConfirm={() => change(HostingSnapshotAction.RESTORE, snapshot.id)}>
            <p>{t("Players will disconnect. Nexus keeps the current world as a rollback point before starting the restored world.")}</p>
          </ConfirmDialog>
          {snapshot.restorePoint && !snapshot.rollback && <ConfirmDialog label={t("Remove point")} title={t("Remove this restore point?")} disabled={busy}
            onConfirm={() => change(HostingSnapshotAction.DELETE_POINT, snapshot.id)}>
            <p>{t("After removal, the automatic retention policy applies to this archive.")}</p>
          </ConfirmDialog>}
        </div>
      </li>;
    })}</ul>
  </section>;
}

function sizeLabel(size: bigint) {
  return `${(Number(size) / (1 << 20)).toLocaleString(undefined, { maximumFractionDigits: 1 })} MiB`;
}

function WorldUpload({ id, world, reload }: { id: string; world: GetHostingResponse; reload: () => void }) {
  const { t } = useLanguage();
  const [file, setFile] = useState<File>();
  const fileInput = useRef<HTMLInputElement>(null);
  const ticketRef = useRef<{ file: File; ticket: BeginHostingUploadResponse } | undefined>(undefined);
  const [status, setStatus] = useState("");
  const action = useAction();
  const limit = world.limits?.uploadBytes ?? 0n;
  async function upload(chosen: File) {
    setStatus(t("Uploading world…"));
    try {
      const prior = ticketRef.current;
      const expires = Number(prior?.ticket.expiresAt?.seconds ?? 0n) * 1000;
      const ticket = prior?.file === chosen && Date.now() < expires
        ? prior.ticket
        : await hosting.beginHostingUpload({ id, sizeBytes: BigInt(chosen.size) });
      ticketRef.current = { file: chosen, ticket };
      const result = await fetch(ticket.url, {
        method: "PUT", body: chosen.slice(), credentials: "omit", redirect: "error", referrerPolicy: "no-referrer",
      });
      if (!result.ok) throw new Error(t("World upload was rejected."));
      await hosting.importHostingUpload({ id, uploadId: ticket.uploadId });
      ticketRef.current = undefined;
      setFile(undefined);
      if (fileInput.current) fileInput.current.value = "";
      setStatus(t("World import queued."));
      reload();
    } catch (error) {
      setStatus("");
      throw error;
    }
  }
  const invalid = file && (!file.name.toLowerCase().endsWith(".zip") || BigInt(file.size) > limit || file.size === 0);
  return <section className="card form-stack form-card">
    <h2>{t("Import a world ZIP")}</h2>
    {limit === 0n ? <p>{t("World upload is unavailable for this plan or template.")}</p> : <>
      <p className="muted">{t("Use a vanilla or Paper Java world folder containing level.dat. The upload can be up to")} {sizeLabel(limit)}.</p>
      <label>{t("World ZIP")}<input ref={fileInput} type="file" accept=".zip,application/zip"
        onChange={(event) => { setFile(event.target.files?.[0]); setStatus(""); }} disabled={action.busy} /></label>
      {file && <p>{file.name} · {sizeLabel(BigInt(file.size))}</p>}
      <Notice>{action.error || (invalid && t("Choose a non-empty ZIP within the upload limit."))}</Notice>
      <div className="actions">
        <ConfirmDialog label={t("Upload and import")} title={t("Replace this world?")}
          disabled={!file || !!invalid || action.busy || pending(world.job)}
          onConfirm={() => { if (file) void action.run(() => upload(file)); }}>
          <p>{t("Nexus will stop the world to validate the archive. The current world is kept as a rollback point.")}</p>
        </ConfirmDialog>
      </div>
      {status && <p role="status">{status}</p>}
    </>}
  </section>;
}
