import { currentLanguage } from "./i18n";
import { useLanguage } from "./language";
import { useState } from "react";
import { Link } from "react-router-dom";
import { ShieldCheck, UserPlus } from "lucide-react";
import { auth, players } from "./api";
import { Empty, Notice } from "./components";
import { canAdministerRoles, editableBy, grantableBy, mergeRoleChoice, networkRoles, orderRoles, roleNames, roleSummaries } from "./hosting";
import { useAction, useQuery } from "./hooks";
import { type StaffMember } from "./gen/nexus/v1/player_pb";

function when(seconds?: bigint) {
  return seconds === undefined ? "—" : new Date(Number(seconds) * 1000).toLocaleString(currentLanguage(), { dateStyle: "medium", timeStyle: "short" });
}

function changedBy(principal: string, names: Map<string, string>) {
  if (!principal) return "";
  if (principal.startsWith("player:")) return names.get(principal.slice(7)) ?? "a staff member";
  return principal.startsWith("admin:") ? `operator ${principal.slice(6)}` : principal;
}

function RoleChips({ roles }: { roles: string[] }) {
  const { t } = useLanguage();
  return <span className="role-list">{orderRoles(roles).map((role) =>
    <span key={role} className={`role-chip ${role}`}>{(role === "owner" || role === "admin") && <ShieldCheck size={13} aria-hidden="true" />}{t(roleNames[role])}</span>)}</span>;
}

type Viewer = { uuid: string; roles: string[] };

function RoleFields({ grantable, roles, setRoles, reason, setReason }: {
  grantable: string[]; roles: string[]; setRoles: (roles: string[]) => void; reason: string; setReason: (reason: string) => void;
}) {
  const { t } = useLanguage();
  return <>
    <fieldset className="choice-group"><legend className="sr-only">{t("Roles you can grant")}</legend>{grantable.map((role) =>
      <label key={role} className="check-label" title={t(roleSummaries[role])}><input type="checkbox" checked={roles.includes(role)}
        onChange={(event) => setRoles(event.target.checked ? [...roles, role] : roles.filter((held) => held !== role))} />{t(roleNames[role])}</label>)}
    </fieldset>
    <label>{t("Reason")} <small>{t("Optional. Kept in the audit log and never shown to the player.")}</small>
      <input value={reason} maxLength={256} onChange={(event) => setReason(event.target.value)} /></label>
  </>;
}

/**
 * Staff administration for players whose roles grant other roles (owner, admin, senior moderator). Everyone else
 * sees no such page. The API enforces the same rules.
 */
export function Staff({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const profile = useQuery(async (signal) => (await players.getProfile({ uuid }, { signal })).profile, [uuid]);
  if (profile.loading) return <p role="status">{t("Checking your access…")}</p>;
  const roles = profile.data?.roles ?? [];
  if (!canAdministerRoles(roles)) return <section className="card empty"><h1>{t("Page unavailable")}</h1><Link className="button" to="/">{t("Return home")}</Link></section>;
  return <StaffDirectory viewer={{ uuid, roles }} />;
}

function StaffDirectory({ viewer }: { viewer: Viewer }) {
  const { t } = useLanguage();
  const [role, setRole] = useState("");
  const query = useQuery(async (signal) => (await players.listStaff({ role }, { signal })).staff, [role], 20_000);
  const [status, setStatus] = useState("");
  const names = new Map((query.data ?? []).map((member) => [member.uuid, member.name || member.uuid]));
  const changed = (message: string) => { setStatus(message); query.reload(); };
  return <>
    <div className="page-heading">
      <div><Link className="button" to="/staff/players">{t("Staff panel")}</Link><h1>{t("Staff")}</h1><p>{t("Players with a network role. Moderation ranks follow these roles for online and offline players alike.")}</p></div>
      <label className="filter-label">{t("Role")}<select value={role} onChange={(event) => setRole(event.target.value)}>
        <option value="">{t("All roles")}</option>{networkRoles.map((id) => <option key={id} value={id}>{t(roleNames[id])}</option>)}
      </select></label>
    </div>
    <Notice>{query.error}</Notice>
    <span className="success" role="status">{status}</span>
    {query.loading && <p role="status">{t("Loading staff…")}</p>}
    {query.data?.length === 0 && <Empty title={t("No staff with this role")} />}
    {!!query.data?.length && <ul className="staff-list">{query.data.map((member) =>
      <StaffRow key={member.uuid} viewer={viewer} member={member} names={names} changed={changed} />)}</ul>}
    <AddStaff viewer={viewer} staff={query.data ?? []} changed={changed} />
    <p className="muted staff-note">{t("You can grant")} {grantableBy(viewer.roles).map((role) => t(roleNames[role])).join(", ")}{t(". Owners name admins, and a network operator names the first owner with")} <code>nexusctl players roles set</code>{t(". Every change is recorded in the audit log.")}</p>
  </>;
}

function StaffRow({ viewer, member, names, changed }: { viewer: Viewer; member: StaffMember; names: Map<string, string>; changed: (message: string) => void }) {
  const { t } = useLanguage();
  const grantable = grantableBy(viewer.roles);
  const [editing, setEditing] = useState(false);
  const [roles, setRoles] = useState<string[]>([]);
  const [reason, setReason] = useState("");
  const action = useAction();
  const name = member.name || t("Has not joined yet");
  const by = changedBy(member.updatedBy, names);
  return <li className="card staff-row">
    <div className="staff-summary">
      <div><h2>{name}</h2><p className="muted"><code>{member.uuid}</code></p></div>
      <RoleChips roles={member.roles} />
      <dl className="staff-facts">
        <div><dt>{t("Last seen")}</dt><dd>{when(member.lastSeen?.seconds)}</dd></div>
        <div><dt>{t("Roles changed")}</dt><dd>{member.updatedAt ? `${when(member.updatedAt.seconds)}${by ? ` by ${by}` : ""}` : "—"}</dd></div>
      </dl>
      {editableBy(viewer, member)
        ? !editing && <button className="button" onClick={() => { setRoles(member.roles.filter((held) => grantable.includes(held))); setReason(""); setEditing(true); }}>{t("Change roles")}</button>
        : <span className="muted">{member.uuid === viewer.uuid ? t("Your roles") : t("Managed by higher-ranked staff")}</span>}
    </div>
    {editing && <form className="form-stack staff-edit" onSubmit={(event) => {
      event.preventDefault();
      void action.run(async () => {
        const next = mergeRoleChoice(member.roles, roles, grantable);
        await players.setPlayerRoles({ uuid: member.uuid, roles: next, reason: reason.trim() });
        setEditing(false);
        changed(next.length ? `Updated ${name}.` : `Removed every role from ${name}.`);
      });
    }}>
      <RoleFields grantable={grantable} roles={roles} setRoles={setRoles} reason={reason} setReason={setReason} />
      <Notice>{action.error}</Notice>
      <div className="actions">
        <button className="button primary" disabled={action.busy}>{mergeRoleChoice(member.roles, roles, grantable).length ? t("Save roles") : t("Remove from staff")}</button>
        <button type="button" className="button subtle" disabled={action.busy} onClick={() => setEditing(false)}>{t("Cancel")}</button>
      </div>
    </form>}
  </li>;
}

function AddStaff({ viewer, staff, changed }: { viewer: Viewer; staff: StaffMember[]; changed: (message: string) => void }) {
  const { t } = useLanguage();
  const grantable = grantableBy(viewer.roles);
  const [name, setName] = useState("");
  const [roles, setRoles] = useState<string[]>(grantable.includes("helper") ? ["helper"] : grantable.slice(0, 1));
  const [reason, setReason] = useState("");
  const action = useAction();
  return <form className="card form-stack form-card staff-add" onSubmit={(event) => {
    event.preventDefault();
    void action.run(async () => {
      if (!roles.length) throw new Error(t("Choose at least one role."));
      const { player } = await auth.resolveMinecraftPlayer({ name: name.trim() });
      if (!player) throw new Error(t("Minecraft player not found."));
      // Keep the roles the player already holds; the staff list names every player with a role.
      const current = staff.find((member) => member.uuid === player.uuid)?.roles ?? [];
      const next = orderRoles([...current, ...roles]);
      await players.setPlayerRoles({ uuid: player.uuid, roles: next, reason: reason.trim() });
      setName("");
      setReason("");
      changed(`${player.name} now has ${next.map((role) => t(roleNames[role])).join(", ")}.`);
    });
  }}>
    <h2>{t("Add staff")}</h2>
    <label>{t("Minecraft name")}<input required value={name} maxLength={16} autoComplete="off" autoCapitalize="none" autoCorrect="off" spellCheck={false} placeholder={t("Player name")} onChange={(event) => setName(event.target.value)} /></label>
    <RoleFields grantable={grantable} roles={roles} setRoles={setRoles} reason={reason} setReason={setReason} />
    <Notice>{action.error}</Notice>
    <div className="actions"><button className="button primary" disabled={action.busy}><UserPlus size={16} /> {t("Give roles")}</button></div>
  </form>;
}
