import { useLanguage } from "./language";
import { useState } from "react";
import { Link } from "react-router-dom";
import { ArrowRight, Moon, Play, Plus, Settings2 } from "lucide-react";
import { listAll, servers } from "./api";
import { ConfirmDialog, Empty, Notice, PlanPauseNote, ServerCard } from "./components";
import { isOverQuota, refusedByPlan } from "./hosting";
import { useAction, useQuery } from "./hooks";
import { ServerKind, ServerPhase } from "./gen/nexus/v1/common_pb";
import { type Server } from "./gen/nexus/v1/server_pb";

export function ownedServers(uuid: string, signal: AbortSignal) {
  return listAll({ ownerUuid: uuid, viewerUuid: uuid, orderBy: "created_desc" }, signal);
}

export function MyServers({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const query = useQuery((signal) => ownedServers(uuid, signal), [uuid], 5000);
  return <>
    <div className="page-heading">
      <div><h1>{t("My servers")}</h1><p>{t("Manage your worlds, invites and Minecraft addresses.")}</p></div>
      <Link className="button primary" to="/servers/new"><Plus size={19} /> {t("Create server")}</Link>
    </div>
    <Notice>{query.error && <>{query.error} <button className="text-link" onClick={query.reload}>{t("Refresh")}</button></>}</Notice>
    {query.loading && <p role="status">{t("Loading your servers…")}</p>}
    {query.data?.length === 0 && <Empty title={t("Create your first server")}><p>{t("Pick a survival world or a custom minigame.")}</p><Link className="button primary" to="/servers/new">{t("Choose a template")} <ArrowRight size={16} /></Link></Empty>}
    {query.data && <div className="card-grid">
      {query.data.map((server) => <OwnedCard key={server.id} server={server} uuid={uuid} reload={query.reload} />)}
    </div>}
  </>;
}

function OwnedCard({ server, uuid, reload }: { server: Server; uuid: string; reload: () => void }) {
  const { t } = useLanguage();
  const action = useAction();
  const [refused, setRefused] = useState(false);
  const paused = isOverQuota(server.tags);
  const online = server.phase === ServerPhase.READY;
  const sleeping = server.phase === ServerPhase.HIBERNATED;
  const canStart = sleeping || server.phase === ServerPhase.FAILED;
  const persistent = server.kind === ServerKind.PERSISTENT;
  const request = { id: server.id, actorUuid: uuid };
  return <ServerCard server={server}>
    {(paused || refused) && <PlanPauseNote owner />}
    <div className="actions">
      {online && <button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
        await servers.stopServer(request);
        reload();
      })}><Moon size={16} />{persistent ? t("Hibernate") : t("Stop")}</button>}
      {canStart && <button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
        // A paused server is still asked: an upgrade or a freed slot clears the pause on the next start.
        try {
          await servers.startServer(request);
          setRefused(false);
        } catch (error) {
          if (!refusedByPlan(error, server.tags)) throw error;
          setRefused(true);
        }
        reload();
      })}><Play size={16} />{paused ? t("Try to resume") : sleeping ? t("Wake") : t("Start")}</button>}
      <Link className="button" to={`/servers/${encodeURIComponent(server.id)}`}><Settings2 size={16} /> {t("Settings")}</Link>
      <ConfirmDialog label={t("Delete")} title={t("Delete {name}?", { name: server.displayName })} disabled={action.busy} onConfirm={() => void action.run(async () => {
        await servers.deleteServer(request);
        reload();
      })}><p>{t("The server and its saved world will be deleted permanently.")}</p></ConfirmDialog>
    </div>
    <Notice>{action.error}</Notice>
  </ServerCard>;
}
