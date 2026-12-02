import { useEffect, useState, type FormEvent, type ReactNode } from "react";
import { Link, NavLink, useParams, useSearchParams } from "react-router-dom";
import { timestampDate, type Timestamp } from "@bufbuild/protobuf/wkt";
import { moderation, players, progression, staff } from "./api";
import { Notice } from "./components";
import { type PlayerProfile } from "./gen/nexus/v1/player_pb";
import { ReportCategory, ReportState, PunishmentKind, type Punishment, type Report } from "./gen/nexus/v1/moderation_pb";
import { type RankedReviewHold } from "./gen/nexus/v1/progression_pb";
import { ServerPhase } from "./gen/nexus/v1/common_pb";
import { StaffAuditSource } from "./gen/nexus/v1/staff_pb";
import { useAction, useQuery } from "./hooks";
import { canAdministerRoles, rankOf, roleNames, roleRanks } from "./hosting";
import { useLanguage } from "./language";
import {
  canNote, canResolve, canViewStaff, claimRequest, evidenceUrl, extendRequest, issueRequest,
  maxPunishmentSeconds, mayUseIP, noteRequest, punishmentActions, punishmentKinds, punishmentNames, rankedRequest,
  resolveRequest, revokeRequest, staffViews, temporary,
} from "./staff-model";
import "./staff-panel.css";

type Viewer = { uuid: string; rank: number };

function When({ at }: { at?: Timestamp }) {
  const { locale } = useLanguage();
  if (!at) return <span>—</span>;
  const date = timestampDate(at);
  return <time dateTime={date.toISOString()}>{date.toLocaleString(locale, { dateStyle: "medium", timeStyle: "short" })}</time>;
}

function PlayerLink({ uuid }: { uuid: string }) {
  return <Link className="staff-text-link" to={`/staff/players?player=${encodeURIComponent(uuid)}`}>{uuid}</Link>;
}

function Records<T>({ rows, empty, children }: { rows: T[]; empty: string; children: (row: T) => ReactNode }) {
  if (rows.length === 0) return <p className="muted">{empty}</p>;
  return <div className="staff-records">{rows.map(children)}</div>;
}

function PageControls({ token, setToken, next, title }: { token: string; setToken: (value: string) => void; next?: string; title: string }) {
  const { t } = useLanguage();
  if (!token && !next) return null;
  return <nav className="actions" aria-label={title}>
    {token && <button type="button" className="button" onClick={() => setToken("")}>{t("First page")}</button>}
    {next && <button type="button" className="button" onClick={() => setToken(next)}>{t("Next page")}</button>}
  </nav>;
}

export function StaffPanel({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const { view = "players" } = useParams();
  const profile = useQuery(async (signal) => (await players.getProfile({ uuid }, { signal })).profile, [uuid], 20_000);
  if (profile.loading) return <p role="status">{t("Checking your access…")}</p>;
  if (profile.error) return <Notice>{profile.error} <button className="text-link" onClick={profile.reload}>{t("Retry")}</button></Notice>;
  const roles = profile.data?.roles;
  if (!canViewStaff(roles, view)) return <section className="card empty"><h1>{t("Page unavailable")}</h1><Link className="button" to="/">{t("Return home")}</Link></section>;
  const viewer = { uuid, rank: rankOf(roles) };
  return <section className="staff-panel">
    <nav className="staff-nav" aria-label={t("Staff navigation")}>
      {Object.entries(staffViews).filter(([path]) => canViewStaff(roles, path)).map(([path, { title }]) =>
        <NavLink key={path} to={`/staff/${path}`}>{t(title)}</NavLink>)}
      {canAdministerRoles(roles) && <Link to="/staff">{t("Manage roles")}</Link>}
    </nav>
    <h1>{t(staffViews[view].title)}</h1>
    {view === "players" && <PlayerLookup viewer={viewer} />}
    {view === "reports" && <ReportList key="queue" viewer={viewer} />}
    {view === "ranked" && <RankedList key="ranked" viewer={viewer} />}
    {view === "audit" && <AuditLog rank={viewer.rank} />}
    {view === "servers" && <ServerOverview />}
  </section>;
}

function PlayerLookup({ viewer }: { viewer: Viewer }) {
  const { t } = useLanguage();
  const [params, setParams] = useSearchParams();
  const query = params.get("player") ?? "";
  const result = useQuery((signal) => query ? staff.lookupStaffPlayer({ query }, { signal }) : Promise.resolve(undefined), [query]);
  return <>
    <form className="card staff-inline-form" onSubmit={(event) => {
      event.preventDefault();
      const value = String(new FormData(event.currentTarget).get("player") ?? "").trim();
      if (value) {
        if (value === query) result.reload();
        else setParams({ player: value });
      }
    }}>
      <label>{t("Minecraft name or UUID")}<input key={query} name="player" required maxLength={36} defaultValue={query}
        autoComplete="off" autoCapitalize="none" spellCheck={false} /></label>
      <button className="button primary">{t("Look up player")}</button>
    </form>
    <Notice>{result.error}</Notice>
    {query && result.loading && <p role="status">{t("Looking up player…")}</p>}
    {result.data?.profile && <PlayerDetails key={result.data.profile.uuid} player={result.data.profile} viewer={viewer}
      currentServer={result.data.currentServerId} presence={result.data.presenceAvailable} muteLimit={Number(result.data.helperMuteMaxSeconds)} />}
  </>;
}

function PlayerDetails({ player, viewer, currentServer, presence, muteLimit }: {
  player: PlayerProfile; viewer: Viewer; currentServer: string; presence: boolean; muteLimit: number;
}) {
  const { t } = useLanguage();
  const full = viewer.rank >= roleRanks.moderator;
  const [revision, setRevision] = useState(0);
  const changed = () => setRevision((value) => value + 1);
  const targetRank = rankOf(player.roles);
  return <>
    <article className="card staff-record">
      <h2>{player.name || t("Minecraft player")}</h2>
      <code>{player.uuid}</code>
      <dl className="staff-details">
        <div><dt>{t("Roles")}</dt><dd>{player.roles.map((role) => t(roleNames[role] ?? role)).join(", ") || t("No network roles")}</dd></div>
        <div><dt>{t("Last login")}</dt><dd><When at={player.lastSeen} /></dd></div>
        {full && <div><dt>{t("Current server")}</dt><dd>{presence ? currentServer || t("No active backend") : t("Presence unavailable")}</dd></div>}
      </dl>
    </article>
    {viewer.rank > targetRank && <IssueForm player={player.uuid} rank={viewer.rank} muteLimit={muteLimit} changed={changed} />}
    {full && <PunishmentHistory player={player.uuid} rank={viewer.rank} targetRank={targetRank} revision={revision} />}
    {full && <AltLookup player={player.uuid} />}
    <section className="staff-section"><h2>{t("Player reports")}</h2><ReportList viewer={viewer} player={player.uuid} /></section>
    {full && <section className="staff-section"><h2>{t("Ranked holds")}</h2><RankedList viewer={viewer} player={player.uuid} /></section>}
  </>;
}

function IssueForm({ player, rank, muteLimit, changed }: { player: string; rank: number; muteLimit: number; changed: () => void }) {
  const { t } = useLanguage();
  const [kind, setKind] = useState(PunishmentKind.WARN);
  const action = useAction();
  const [status, setStatus] = useState("");
  return <details className="card staff-record">
    <summary>{t("Issue punishment")}</summary>
    <form className="form-stack" onSubmit={(event) => {
      event.preventDefault();
      const form = event.currentTarget;
      const fields = new FormData(form);
      setStatus("");
      void action.run(async () => {
        await moderation.issuePunishment(issueRequest(player, rank, muteLimit, kind, fields));
        form.reset();
        setKind(PunishmentKind.WARN);
        setStatus(t("Punishment issued."));
        changed();
      });
    }}>
      <label>{t("Punishment")}<select value={kind} onChange={(event) => setKind(Number(event.target.value))}>
        {punishmentKinds(rank).map((value) => <option key={value} value={value}>{t(punishmentNames[value])}</option>)}
      </select></label>
      {temporary(kind) && <label>{t("Duration in seconds")}<input name="duration" type="number" min="1" step="1" required
        max={rank === roleRanks.helper ? Math.min(muteLimit, maxPunishmentSeconds) : maxPunishmentSeconds} />
        {rank === roleRanks.helper && <small>{t("Helper limit")} · {muteLimit.toLocaleString()} {t("seconds")}</small>}
      </label>}
      <label>{t("Server ID")} <small>{t("Leave blank for network-wide.")}</small><input name="serverId" maxLength={253} /></label>
      {mayUseIP(rank, kind) && <label>{t("IP digest")} <small>{t("Optional HMAC-SHA256 digest")}</small>
        <input name="ipHash" pattern="[a-f0-9]{64}" maxLength={64} autoComplete="off" spellCheck={false} />
      </label>}
      <label>{t("Reason")}<textarea name="reason" rows={2} required maxLength={1024} /></label>
      <label>{t("Evidence link or reference")}<input name="evidence" maxLength={4096} /></label>
      <Notice>{action.error}</Notice>
      <p className="success" role="status">{status}</p>
      <div className="actions"><button className="button primary" disabled={action.busy}>{t("Issue punishment")}</button></div>
    </form>
  </details>;
}

function Evidence({ value }: { value: string }) {
  const { t } = useLanguage();
  const href = evidenceUrl(value);
  return <p>{t("Evidence")} · {href ? <a className="staff-text-link" href={href} target="_blank" rel="noopener noreferrer">{value}</a> : value}</p>;
}

function PunishmentHistory({ player, rank, targetRank, revision }: {
  player: string; rank: number; targetRank: number; revision: number;
}) {
  const { t } = useLanguage();
  const [token, setToken] = useState("");
  const [status, setStatus] = useState("");
  const page = useQuery((signal) => moderation.history({ playerUuid: player, pageToken: token }, { signal }), [player, token]);
  useEffect(() => { if (revision) page.reload(); }, [revision, page.reload]);
  const changed = (message: string) => { setStatus(message); page.reload(); };
  return <section className="staff-section">
    <h2>{t("Punishment history")}</h2>
    <p className="success" role="status">{status}</p>
    <Notice>{page.error}</Notice>
    {page.loading && <p role="status">{t("Loading punishments…")}</p>}
    {page.data && <Records rows={page.data.punishments} empty={t("No punishments.")}>{(p) =>
      <PunishmentRecord key={p.id} punishment={p} rank={rank} targetRank={targetRank} changed={changed} />}
    </Records>}
    <PageControls token={token} setToken={setToken} next={page.data?.nextPageToken} title={t("Punishment pages")} />
  </section>;
}

function PunishmentRecord({ punishment: p, rank, targetRank, changed }: {
  punishment: Punishment; rank: number; targetRank: number; changed: (message: string) => void;
}) {
  const { t } = useLanguage();
  const { revoke, extend } = punishmentActions(p, rank, targetRank);
  return <article className="card staff-record">
    <h3>{t(punishmentNames[p.kind] ?? "Unknown punishment")}</h3>
    <p>{p.reason}</p>
    <dl className="staff-details">
      <div><dt>{t("Scope")}</dt><dd>{p.serverId || t("Network-wide")}{p.matchesIp && ` · ${t("IP-linked")}`}</dd></div>
      <div><dt>{t("Issued")}</dt><dd><When at={p.issuedAt} /> · {p.issuedBy}</dd></div>
      {p.expiresAt && <div><dt>{t("Expiry")}</dt><dd><When at={p.expiresAt} /></dd></div>}
      {p.revokedAt && <div><dt>{t("Revoked")}</dt><dd><When at={p.revokedAt} /> · {p.revokedBy} · {p.revokeReason}</dd></div>}
    </dl>
    {p.evidence && <Evidence value={p.evidence} />}
    {revoke && <StaffAction label={t("Revoke punishment")} completed={() => changed(t("Punishment revoked."))}
      submit={(fields) => moderation.revokePunishment(revokeRequest(p.id, field(fields, "message")))} />}
    {extend && <StaffAction label={t("Extend punishment")} completed={() => changed(t("Punishment extended."))}
      submit={(fields) => moderation.extendPunishment(extendRequest(p, field(fields, "duration"), field(fields, "message")))}>
      <label>{t("Seconds to add to the current expiry")}<input name="duration" type="number" required min="1" max={maxPunishmentSeconds} /></label>
    </StaffAction>}
  </article>;
}

function AltLookup({ player }: { player: string }) {
  const { t } = useLanguage();
  const [open, setOpen] = useState(false);
  const query = useQuery((signal) => open ? moderation.findAlts({ playerUuid: player }, { signal }) : Promise.resolve(undefined), [player, open]);
  return <details className="card staff-record" onToggle={(event) => setOpen(event.currentTarget.open)}>
    <summary>{t("Associated accounts")}</summary>
    <p className="muted">{t("These accounts shared an IP digest within the last 30 days. Treat them as investigative leads.")}</p>
    <Notice>{query.error}</Notice>
    {query.loading && open && <p role="status">{t("Looking up associated accounts…")}</p>}
    {query.data && <Records rows={query.data.playerUuids} empty={t("No recent associations.")}>{(uuid) => <PlayerLink key={uuid} uuid={uuid} />}</Records>}
    {query.data?.truncated && <p>{t("Additional associations were omitted.")}</p>}
  </details>;
}

const reportStates: Record<ReportState, string> = {
  [ReportState.UNSPECIFIED]: "All states", [ReportState.OPEN]: "Open",
  [ReportState.CLAIMED]: "Claimed", [ReportState.RESOLVED]: "Resolved",
};
const categories: Record<ReportCategory, string> = {
  [ReportCategory.UNSPECIFIED]: "Uncategorized", [ReportCategory.CHEATING]: "Cheating",
  [ReportCategory.CHAT]: "Chat", [ReportCategory.GRIEFING]: "Griefing", [ReportCategory.OTHER]: "Other",
};

function ReportList({ viewer, player }: { viewer: Viewer; player?: string }) {
  const { t } = useLanguage();
  const [state, setState] = useState(player ? ReportState.UNSPECIFIED : ReportState.OPEN);
  const [token, setToken] = useState("");
  const [status, setStatus] = useState("");
  const page = useQuery((signal) => moderation.listReports({ targetUuid: player, state, pageToken: token }, { signal }), [player, state, token]);
  return <div className="staff-section">
    {!player && <label className="staff-filter">{t("Report state")}<select value={state} onChange={(event) => {
      setState(Number(event.target.value)); setToken(""); setStatus("");
    }}>
      {Object.entries(reportStates).map(([id, label]) => <option key={id} value={id}>{t(label)}</option>)}
    </select></label>}
    <Notice>{page.error}</Notice>
    <p className="success" role="status">{status}</p>
    {page.loading && <p role="status">{t("Loading reports…")}</p>}
    {page.data && <Records rows={page.data.reports} empty={t("No reports in this view.")}>{(report) =>
      <ReportRecord key={report.id} report={report} viewer={viewer} heading={player ? "h3" : "h2"} changed={(message) => { setStatus(message); page.reload(); }} />}
    </Records>}
    <PageControls token={token} setToken={setToken} next={page.data?.nextPageToken} title={t("Report pages")} />
  </div>;
}

function ReportRecord({ report: r, viewer, heading: Heading, changed }: { report: Report; viewer: Viewer; heading: "h2" | "h3"; changed: (message: string) => void }) {
  const { t } = useLanguage();
  const action = useAction();
  const guard = r.message.startsWith("[NexusGuard]");
  return <article className="card staff-record">
    <Heading>{guard ? "NexusGuard" : t(categories[r.category])} <span className="staff-status">{t(reportStates[r.state])}</span></Heading>
    <p className="staff-message">{r.message}</p>
    <dl className="staff-details">
      <div><dt>{t("Target")}</dt><dd><PlayerLink uuid={r.targetUuid} /></dd></div>
      {!guard && <div><dt>{t("Reporter")}</dt><dd><PlayerLink uuid={r.reporterUuid} /></dd></div>}
      <div><dt>{t("Server")}</dt><dd>{r.serverId}</dd></div>
      <div><dt>{t("Filed")}</dt><dd><When at={r.createdAt} /></dd></div>
      {r.claimedBy && <div><dt>{t("Claimed by")}</dt><dd>{r.claimedBy}</dd></div>}
    </dl>
    {!!r.chatContext.length && <details><summary>{t("Chat evidence")}</summary><ul className="staff-lines">{r.chatContext.map((line, index) =>
      <li key={index}><When at={line.at} /> · <strong>{line.playerName}</strong> {line.message}</li>)}</ul></details>}
    {!!r.notes.length && <details><summary>{t("Staff notes")} · {r.notes.length}</summary><ul className="staff-lines">{r.notes.map((note, index) =>
      <li key={index}><When at={note.at} /> · {note.actor}<p className="staff-message">{note.message}</p></li>)}</ul></details>}
    {r.resolution && <div><h4>{t("Resolution")}</h4><p className="staff-message">{r.resolution}</p><p className="muted"><When at={r.resolvedAt} /> · {r.resolvedBy}</p></div>}
    <Notice>{action.error}</Notice>
    {r.state === ReportState.OPEN && <div className="actions"><button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
      await moderation.claimReport(claimRequest(r.id)); changed(t("Report claimed."));
    })}>{t("Claim report")}</button></div>}
    {canNote(r, viewer.rank, viewer.uuid) && <StaffAction label={t("Add staff note")} messageLabel={t("Note")}
      completed={() => changed(t("Note added."))} submit={(fields) => moderation.addReportNote(noteRequest(r.id, field(fields, "message")))} />}
    {canResolve(r, viewer.rank, viewer.uuid) && <StaffAction label={t("Resolve report")} messageLabel={t("Resolution")}
      completed={() => changed(t("Report resolved."))} submit={(fields) => moderation.resolveReport(resolveRequest(r.id, field(fields, "message")))} />}
  </article>;
}

function field(fields: FormData, key: string) {
  return String(fields.get(key) ?? "");
}

function StaffAction({ label, messageLabel, max = 1024, submit, completed, children }: {
  label: string; messageLabel?: string; max?: number; submit: (fields: FormData) => Promise<unknown>; completed: () => void; children?: ReactNode;
}) {
  const { t } = useLanguage();
  const action = useAction();
  const onSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = event.currentTarget;
    const fields = new FormData(form);
    void action.run(async () => {
      await submit(fields);
      form.reset();
      const details = form.closest("details");
      if (details) {
        details.open = false;
        details.querySelector("summary")?.focus();
      }
      completed();
    });
  };
  return <details>
    <summary>{label}</summary>
    <form className="form-stack" onSubmit={onSubmit}>
      {children}
      <label>{messageLabel ?? t("Reason")}<textarea name="message" maxLength={max} required rows={2} /></label>
      <Notice>{action.error}</Notice>
      <div className="actions"><button className="button primary" disabled={action.busy}>{label}</button></div>
    </form>
  </details>;
}

function RankedList({ viewer, player }: { viewer: Viewer; player?: string }) {
  const { t } = useLanguage();
  const [token, setToken] = useState("");
  const [status, setStatus] = useState("");
  const page = useQuery((signal) => progression.listRankedReviews({ playerUuid: player, pageToken: token }, { signal }), [player, token]);
  return <div className="staff-section">
    <Notice>{page.error}</Notice>
    <p className="success" role="status">{status}</p>
    {page.loading && <p role="status">{t("Loading ranked holds…")}</p>}
    {page.data && <Records rows={page.data.holds} empty={t("No pending ranked holds.")}>{(hold) =>
      <RankedRecord key={`${hold.serverId}/${hold.resultId}`} hold={hold} heading={player ? "h3" : "h2"} admin={viewer.rank >= roleRanks.admin}
        changed={(message) => { setStatus(message); page.reload(); }} />}
    </Records>}
    <PageControls token={token} setToken={setToken} next={page.data?.nextPageToken} title={t("Ranked review pages")} />
  </div>;
}

function RankedRecord({ hold, admin, heading: Heading, changed }: { hold: RankedReviewHold; heading: "h2" | "h3"; admin: boolean; changed: (message: string) => void }) {
  const { t } = useLanguage();
  return <article className="card staff-record">
    <Heading>{hold.game} · {hold.mode}</Heading>
    <dl className="staff-details">
      <div><dt>{t("Flagged player")}</dt><dd><PlayerLink uuid={hold.flaggedPlayerUuid} /></dd></div>
      <div><dt>{t("Match result")}</dt><dd>{hold.resultId}</dd></div>
      <div><dt>{t("Server")}</dt><dd>{hold.serverId}</dd></div>
      <div><dt>{t("Played")}</dt><dd><When at={hold.playedAt} /></dd></div>
    </dl>
    <GuardEvidence hold={hold} />
    {admin && <>
      <StaffAction label={t("Clear hold and apply rating")} max={512}
        submit={(fields) => progression.reviewRankedResult(rankedRequest(hold, "clear", field(fields, "message")))}
        completed={() => changed(t("Ranked hold cleared."))} />
      <StaffAction label={t("Confirm hold and exclude rating")} max={512}
        submit={(fields) => progression.reviewRankedResult(rankedRequest(hold, "confirm", field(fields, "message")))}
        completed={() => changed(t("Ranked hold confirmed."))} />
    </>}
  </article>;
}

function GuardEvidence({ hold }: { hold: RankedReviewHold }) {
  const { t } = useLanguage();
  const [open, setOpen] = useState(false);
  const [token, setToken] = useState("");
  const query = useQuery((signal) => open ? moderation.listReports({
    targetUuid: hold.flaggedPlayerUuid, serverId: hold.serverId, guardOnly: true, pageToken: token,
  }, { signal }) : Promise.resolve(undefined), [hold.flaggedPlayerUuid, hold.serverId, open, token]);
  return <details onToggle={(event) => setOpen(event.currentTarget.open)}>
    <summary>{t("NexusGuard evidence from this server")}</summary>
    <Notice>{query.error}</Notice>
    {query.loading && open && <p role="status">{t("Loading evidence…")}</p>}
    {query.data && <Records rows={query.data.reports} empty={t("No guard reports for this player on this server.")}>{(report) =>
      <div className="staff-line" key={report.id}><When at={report.createdAt} /><p className="staff-message">{report.message}</p></div>}
    </Records>}
    {open && <PageControls token={token} setToken={setToken} next={query.data?.nextPageToken} title={t("Evidence pages")} />}
  </details>;
}

const auditSources = [
  { id: StaffAuditSource.MODERATION, title: "Moderation", rank: roleRanks.moderator },
  { id: StaffAuditSource.ROLES, title: "Role changes", rank: roleRanks.moderator },
  { id: StaffAuditSource.TOURNAMENTS, title: "Tournaments and events", rank: roleRanks.moderator },
  { id: StaffAuditSource.HOSTING_CONSOLE, title: "Hosting console", rank: roleRanks.admin },
  { id: StaffAuditSource.RANKED_REVIEWS, title: "Ranked reviews", rank: roleRanks.admin },
];

function AuditLog({ rank }: { rank: number }) {
  const { t } = useLanguage();
  const [source, setSource] = useState(StaffAuditSource.MODERATION);
  const [filter, setFilter] = useState({ actor: "", target: "", action: "" });
  const query = useQuery((signal) => staff.listStaffAudit({ source, ...filter }, { signal }), [source, filter]);
  return <>
    <form className="card staff-inline-form" onSubmit={(event) => {
      event.preventDefault();
      const data = new FormData(event.currentTarget);
      const next = { actor: field(data, "actor").trim(), target: field(data, "target").trim(), action: field(data, "action").trim() };
      if (next.actor === filter.actor && next.target === filter.target && next.action === filter.action) query.reload();
      else setFilter(next);
    }}>
      <label>{t("Source")}<select value={source} onChange={(event) => setSource(Number(event.target.value))}>
        {auditSources.filter((item) => rank >= item.rank).map((item) => <option key={item.id} value={item.id}>{t(item.title)}</option>)}
      </select></label>
      <label>{t("Actor")}<input name="actor" maxLength={256} /></label>
      <label>{t("Target ID")}<input name="target" maxLength={256} /></label>
      <label>{t("Action")}<input name="action" maxLength={256} /></label>
      <button className="button primary">{t("Apply filters")}</button>
    </form>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">{t("Loading audit entries…")}</p>}
    {query.data?.truncated && <p className="muted">{t("Showing the latest 100 matches. Add an exact filter to narrow the results.")}</p>}
    {query.data && <Records rows={query.data.entries} empty={t("No matching audit entries.")}>{(entry) =>
      <article className="card staff-record" key={`${entry.at?.seconds}/${entry.at?.nanos}/${entry.actor}/${entry.action}/${entry.target}`}>
        <h2>{entry.action} <span className="staff-status">{entry.result}</span></h2>
        <dl className="staff-details">
          <div><dt>{t("At")}</dt><dd><When at={entry.at} /></dd></div>
          <div><dt>{t("Actor")}</dt><dd>{entry.actor}</dd></div>
          {entry.principal && entry.principal !== entry.actor && <div><dt>{t("Principal")}</dt><dd>{entry.principal}</dd></div>}
          {entry.target && <div><dt>{t("Target ID")}</dt><dd>{entry.target}</dd></div>}
        </dl>
        {entry.detail && <p className="staff-message">{entry.detail}</p>}
      </article>}
    </Records>}
  </>;
}

function ServerOverview() {
  const { t } = useLanguage();
  const query = useQuery((signal) => staff.getStaffOverview({}, { signal }), [], 15_000);
  const data = query.data;
  return <>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">{t("Loading server overview…")}</p>}
    {data && <>
      <dl className="card staff-record staff-details">
        <div><dt>{t("Reporting servers")}</dt><dd>{data.liveCountsAvailable ? data.reportingServers : t("Unavailable")}</dd></div>
        <div><dt>{t("Online players")}</dt><dd>{data.liveCountsAvailable ? data.onlinePlayers : t("Unavailable")}</dd></div>
      </dl>
      <section className="staff-section"><h2>{t("Fleets")}</h2>
        <Records rows={data.fleets} empty={t("No fleets configured.")}>{(fleet) => <article key={fleet.id} className="card staff-record">
          <h3>{fleet.id}</h3>
          <dl className="staff-details">
            <div><dt>{t("Template")}</dt><dd>{fleet.template}</dd></div>
            <div><dt>{t("Ready replicas")}</dt><dd>{fleet.ready} / {fleet.replicas}</dd></div>
            <div><dt>{t("Joinable")}</dt><dd>{fleet.joinable}</dd></div>
            <div><dt>{t("In game")}</dt><dd>{fleet.inGame}</dd></div>
            <div><dt>{t("Players")}</dt><dd>{fleet.players}</dd></div>
          </dl>
        </article>}</Records>
      </section>
      <section className="staff-section"><h2>{t("Official realms")}</h2>
        <Records rows={data.officialRealms} empty={t("No official realms configured.")}>{(realm) => <article key={realm.id} className="card staff-record">
          <h3>{realm.name || realm.id}</h3>
          <dl className="staff-details">
            <div><dt>{t("Server")}</dt><dd>{realm.id}</dd></div>
            <div><dt>{t("Phase")}</dt><dd>{(ServerPhase[realm.phase] ?? "").toLowerCase().replaceAll("_", " ")}</dd></div>
            <div><dt>{t("Online players")}</dt><dd>{data.liveCountsAvailable ? realm.players : t("Unavailable")}</dd></div>
          </dl>
        </article>}</Records>
      </section>
    </>}
  </>;
}
