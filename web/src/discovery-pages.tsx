import { Link, useParams } from "react-router-dom";
import { useLanguage } from "./language";
import { gameCatalog } from "./games";
import { CopyAddress, Empty } from "./components";
import { playDomain } from "./config";

export function GamePage() {
  const { t } = useLanguage();
  const { game } = useParams();
  const entry = gameCatalog.find(({ id }) => id === game);
  if (!entry) return <Empty title={t("Game unavailable")} />;
  return <article className="card feature">
    <h1>{entry.name}</h1><p>{t(entry.pitch)}</p>
    <div className="actions"><CopyAddress address={playDomain} />
      <Link className="text-link" to={`/leaderboards/${entry.id}`}>{t("View leaderboard")}</Link>
      <Link className="text-link" to="/games">{t("Browse games")}</Link></div>
  </article>;
}

export function PlayersLanding() {
  const { t } = useLanguage();
  return <section className="card feature"><h1>{t("Player profiles")}</h1>
    <p>{t("Find public player profiles through the game leaderboards.")}</p>
    <Link className="text-link" to="/leaderboards">{t("Game leaderboards")}</Link>
  </section>;
}
