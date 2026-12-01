import { useId, useRef, useState, type ReactNode } from "react";
import { Link } from "react-router-dom";
import { Box, Check, CirclePause, Copy, Globe2, Sword, Users, PanelTop, TriangleAlert } from "lucide-react";
import { playDomain } from "./api";
import { isOverQuota } from "./hosting";
import { ServerKind, ServerPhase, Visibility } from "./gen/nexus/v1/common_pb";
import { type Server } from "./gen/nexus/v1/server_pb";

export const games = [
  ["uhc", "UHC"], ["meetup", "UHC Meetup"], ["hungergames", "Hunger Games"], ["skywars", "SkyWars"], ["fightclub", "FightClub"],
];

export function gameName(game: string) {
  return games.find(([id]) => id === game)?.[1] ?? (game === "survival" ? "Survival" : game || "Minecraft");
}

export function Notice({ children }: { children: ReactNode }) {
  return children ? <div className="notice" role="alert"><TriangleAlert size={18} aria-hidden="true" /> <div>{children}</div></div> : null;
}

/** A standing explanation, as opposed to the error a Notice reports. */
export function Callout({ children }: { children: ReactNode }) {
  return <div className="callout" role="note"><CirclePause size={18} aria-hidden="true" /> <div>{children}</div></div>;
}

export function Empty({ title, children }: { title: string; children?: ReactNode }) {
  return <div className="card empty"><PanelTop size={26} aria-hidden="true" /><h2>{title}</h2>{children}</div>;
}

export function CopyAddress({ address }: { address: string }) {
  const [status, setStatus] = useState("");
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  async function copy() {
    window.clearTimeout(timer.current);
    try {
      await navigator.clipboard.writeText(address);
      setStatus("Copied");
    } catch {
      setStatus("Select the address to copy it.");
    }
    timer.current = setTimeout(() => setStatus(""), 2500);
  }
  return (
    <span className="address">
      <code>{address}</code>
      <button className="icon-button" aria-label={status === "Copied" ? "Copied" : `Copy ${address}`} onClick={() => void copy()}>
        {status === "Copied" ? <Check size={16} /> : <Copy size={16} />}
      </button>
      <span role="status" className={status.startsWith("Select") ? "copy-help" : "sr-only"}>{status}</span>
    </span>
  );
}

const phases: Record<number, [string, string]> = {
  [ServerPhase.READY]: ["Online", "online"],
  [ServerPhase.HIBERNATED]: ["Sleeping", "sleeping"],
  [ServerPhase.PENDING]: ["Starting", "pending"],
  [ServerPhase.RESTORING]: ["Restoring", "pending"],
  [ServerPhase.STARTING]: ["Starting", "pending"],
  [ServerPhase.DRAINING]: ["Draining", "pending"],
  [ServerPhase.STOPPING]: ["Stopping", "pending"],
  [ServerPhase.HIBERNATING]: ["Saving", "pending"],
  [ServerPhase.FAILED]: ["Failed", "failed"],
  [ServerPhase.TERMINATED]: ["Stopped", "sleeping"],
};

export function PhaseBadge({ phase }: { phase: ServerPhase }) {
  const [label, style] = phases[phase] ?? ["Unknown", "sleeping"];
  return <span className={`phase ${style}`}><span className="status-dot" />{label}</span>;
}

export function PausedBadge() {
  return <span className="phase paused"><CirclePause size={13} aria-hidden="true" />Paused</span>;
}

/** The server's status: the plan pause wins over the phase, because a paused world cannot be woken. */
export function ServerStatus({ server }: { server: Server }) {
  return isOverQuota(server.tags) ? <PausedBadge /> : <PhaseBadge phase={server.phase} />;
}

export function PlanPauseNote({ owner }: { owner: boolean }) {
  return owner
    ? <Callout><strong>Paused: over your plan’s limit — upgrade or free a slot.</strong> Your world and its save are kept. <Link className="text-link" to="/plans">View plans</Link></Callout>
    : <p className="paused-note"><CirclePause size={15} aria-hidden="true" /> Paused: over its owner’s plan limit.</p>;
}

export function ServerCard({ server, children }: { server: Server; children?: ReactNode }) {
  const persistent = server.kind === ServerKind.PERSISTENT;
  const Icon = persistent ? Box : Sword;
  const hostname = server.hostnames.find((host) => host === `${server.slug}.${playDomain}`) ||
    server.hostnames[0] || `${server.slug}.${playDomain}`;
  return (
    <article className={`card server-card ${persistent ? "survival" : "game"}`}>
      <div className="server-top">
        <span className="server-icon"><Icon size={22} aria-hidden="true" /></span>
        <ServerStatus server={server} />
      </div>
      <div className="server-title">
        <h2>{children ? <Link to={`/servers/${encodeURIComponent(server.id)}`}>{server.displayName}</Link> : server.displayName}</h2>
        <p>{gameName(server.gameType)}{server.region ? ` · ${server.region}` : ""}</p>
      </div>
      {server.description && <p className="server-description">{server.description}</p>}
      <div className="server-meta">
        <span><Users size={16} />{server.onlinePlayers} / {server.maxPlayers} players</span>
        {children && <span><Globe2 size={15} />{visibilityName(server.visibility)}</span>}
      </div>
      <CopyAddress address={hostname} />
      {!children && isOverQuota(server.tags) && <PlanPauseNote owner={false} />}
      {children && <div className="server-actions">{children}</div>}
    </article>
  );
}

export const visibilityOptions = [
  [Visibility.PUBLIC, "Public"],
  [Visibility.UNLISTED, "Unlisted"],
  [Visibility.PRIVATE, "Private"],
] as const;

export function visibilityName(visibility: Visibility) {
  return visibilityOptions.find(([value]) => value === visibility)?.[1] ?? "Private";
}

export function ConfirmDialog({ label, title, children, onConfirm, disabled }: {
  label: string; title: string; children: ReactNode; onConfirm: () => void; disabled?: boolean;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const titleId = useId();
  return <>
    <button className="button danger subtle" disabled={disabled} onClick={() => dialog.current?.showModal()}>{label}</button>
    <dialog className="card confirm-dialog" aria-labelledby={titleId} ref={dialog}>
      <h2 id={titleId}>{title}</h2>
      <div className="muted">{children}</div>
      <form method="dialog" className="actions">
        <button className="button" autoFocus>Cancel</button>
        <button className="button danger" onClick={onConfirm}>{label}</button>
      </form>
    </dialog>
  </>;
}
