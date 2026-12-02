import { LanguageSwitcher, useLanguage } from "./language";
import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { GamePage, PlayersLanding } from "./discovery-pages";
import { Link, Navigate, NavLink, Route, Routes, useLocation, useNavigate } from "react-router-dom";
import { Box, LogOut, Moon, Sun } from "lucide-react";
import { AccountNav, Inventory, PurchaseHistory, Wallet } from "./account";
import { auth, mockMode, players } from "./api";
import { GameLeaderboards, GamesCatalogue, Guilds, PublicProfile } from "./community";
import { Notice } from "./components";
import { CreateServer } from "./create";
import { canViewStaff } from "./staff-model";
import { useAction, useQuery } from "./hooks";
import { Legal, minecraftNotice } from "./legal";
import { sourceOfferHref } from "./source-offer";
import { Login, MicrosoftCallback } from "./login";
import { MyServers } from "./owned";
import { usePageMetadata } from "./page-meta";
import { Plans } from "./profile";
import { Browse, Landing } from "./public";
import { RequirePlayer, useSession } from "./session";
import { ServerSettings } from "./settings";
import { WorldHosting } from "./hosting-world";
import { Staff } from "./staff";
import { BattlePass, CheckoutStatus, ProductDetail, RankComparison, StoreGroup, StoreHome, StoreLayout } from "./store";
import { canViewRevenue } from "./store-model";
import { EventsCalendar, TournamentBracket, TournamentList } from "./tournaments";
import "./styles.css";
import "./tournaments.css";

const StaffPanel = lazy(async () => ({ default: (await import("./staff-panel")).StaffPanel }));
const Revenue = lazy(async () => ({ default: (await import("./revenue")).Revenue }));

function initialTheme() {
  try {
    const stored = localStorage.getItem("nexus:theme");
    if (stored === "dark" || stored === "light") return stored;
  } catch { /* Use the system preference. */ }
  return window.matchMedia("(prefers-color-scheme: light)").matches ? "light" : "dark";
}

function PageUnavailable() {
  const { t } = useLanguage();
  return <section className="card empty"><h1>{t("Page unavailable")}</h1><Link className="button" to="/">{t("Return home")}</Link></section>;
}

export function App() {
  const { t } = useLanguage();
  const [theme, setTheme] = useState<string>();
  const location = useLocation();
  const previousPath = useRef(location.pathname);
  const navigate = useNavigate();
  const session = useSession();
  const action = useAction();
  const viewer = session.session?.player?.uuid;
  const roles = useQuery(async (signal) => viewer ? (await players.getProfile({ uuid: viewer }, { signal })).profile?.roles ?? [] : [], [viewer]);
  const path = location.pathname;
  const accountPage = /^(?:\/account(?:\/|$)|\/plans\/?$|\/servers(?:\/|$))/.test(path);
  const routeOwnsMetadata = /^\/(?:players\/[^/]+|store\/product\/[^/]+|guilds(?:\/[^/]+)?)\/?$/.test(path);
  usePageMetadata(undefined, !routeOwnsMetadata);

  useEffect(() => {
    if (!theme) {
      setTheme(initialTheme());
      return;
    }
    document.documentElement.dataset.theme = theme;
    try { localStorage.setItem("nexus:theme", theme); } catch { /* Theme remains set for this tab. */ }
  }, [theme]);

  useEffect(() => {
    if (previousPath.current !== path) {
      document.getElementById("main")?.focus({ preventScroll: true });
      window.scrollTo(0, 0);
      previousPath.current = path;
    }
  }, [path]);

  return <>
    <a className="skip-link" href="#main">{t("Skip to content")}</a>
    <header className="topbar">
      <div className="shell nav-shell">
        <Link className="wordmark" to="/" aria-label={t("Nexus home")}><span><Box size={21} strokeWidth={2.4} aria-hidden="true" /></span>NEXUS</Link>
        <nav className="nav-links" aria-label={t("Main navigation")}>
          <NavLink to="/games">{t("Games")}</NavLink><NavLink to="/browse">{t("Servers")}</NavLink>
          <NavLink to="/leaderboards">{t("Leaderboards")}</NavLink><NavLink to="/guilds">{t("Guilds")}</NavLink><NavLink to="/store">{t("Store")}</NavLink>
          <NavLink to="/tournaments">{t("Tournaments")}</NavLink>
          {canViewStaff(roles.data, "players") && <NavLink to="/staff/players">{t("Staff")}</NavLink>}
          {canViewRevenue(roles.data) && <NavLink to="/admin/revenue">{t("Revenue")}</NavLink>}
        </nav>
        <div className="nav-actions">
          <LanguageSwitcher key={viewer ?? "guest"} viewer={viewer} />
          <button className="icon-button theme-button" aria-label={theme !== "light" ? t("Use light theme") : t("Use dark theme")} onClick={() => setTheme(theme !== "light" ? "light" : "dark")}>
            {theme !== "light" ? <Sun size={20} /> : <Moon size={19} />}
          </button>
          {session.session?.player ? <>
            <Link className={`account${accountPage ? " active" : ""}`} to="/account"><span aria-hidden="true">{session.session.player.name.charAt(0).toUpperCase()}</span>{session.session.player.name}</Link>
            <button className="icon-button theme-button" aria-label={t("Sign out")} title={t("Sign out")} disabled={action.busy} onClick={() => void action.run(async () => {
              await auth.logout({});
              session.setSession(undefined);
              navigate("/");
            })}><LogOut size={18} /></button>
          </> : <Link className="button nav-signin" to="/login">{t("Sign in")}</Link>}
        </div>
      </div>
    </header>
    <main id="main" className="shell content" tabIndex={-1}>
      <Notice>{action.error}</Notice>
      {accountPage && <AccountNav />}
      <Routes>
        <Route index element={<Landing />} />
        <Route path="/browse" element={<Browse />} />
        <Route path="/login" element={<Login />} />
        <Route path="/auth/microsoft/callback" element={<MicrosoftCallback />} />
        <Route path="/servers" element={<RequirePlayer>{(uuid) => <MyServers uuid={uuid} />}</RequirePlayer>} />
        <Route path="/servers/new" element={<RequirePlayer>{(uuid) => <CreateServer uuid={uuid} />}</RequirePlayer>} />
        <Route path="/servers/:id" element={<RequirePlayer>{(uuid) => <ServerSettings uuid={uuid} />}</RequirePlayer>} />
        <Route path="/servers/:id/hosting/:tab?" element={<RequirePlayer>{() => <WorldHosting />}</RequirePlayer>} />
        <Route path="/profile" element={<Navigate replace to="/account" />} />
        <Route path="/account" element={<RequirePlayer>{(uuid) => <Wallet uuid={uuid} />}</RequirePlayer>} />
        <Route path="/account/inventory" element={<RequirePlayer>{(uuid) => <Inventory key={uuid} uuid={uuid} />}</RequirePlayer>} />
        <Route path="/account/purchases" element={<RequirePlayer>{(uuid) => <PurchaseHistory key={uuid} uuid={uuid} />}</RequirePlayer>} />
        <Route path="/staff" element={<RequirePlayer>{(uuid) => <Staff uuid={uuid} />}</RequirePlayer>} />
        <Route path="/staff/:view" element={<RequirePlayer>{(uuid) => <Suspense fallback={<p role="status">{t("Loading staff…")}</p>}><StaffPanel key={uuid} uuid={uuid} /></Suspense>}</RequirePlayer>} />
        <Route path="/admin/revenue" element={<RequirePlayer>{() => roles.loading ? <p role="status">{t("Checking your roles…")}</p> : roles.error
          ? <Notice>{roles.error} <button className="text-link" onClick={roles.reload}>{t("Retry")}</button></Notice>
          : canViewRevenue(roles.data) ? <Suspense fallback={<p role="status">{t("Loading revenue…")}</p>}><Revenue /></Suspense> : <PageUnavailable />}</RequirePlayer>} />
        <Route path="/leaderboards/:game?" element={<GameLeaderboards />} />
        <Route path="/games" element={<GamesCatalogue />} />
        <Route path="/games/:game" element={<GamePage />} />
        <Route path="/players" element={<PlayersLanding />} />
        <Route path="/players/:uuid" element={<PublicProfile />} />
        <Route path="/guilds/:id?" element={<Guilds />} />
        <Route path="/tournaments" element={<TournamentList />} />
        <Route path="/tournaments/:id" element={<TournamentBracket />} />
        <Route path="/events" element={<EventsCalendar />} />
        <Route path="/plans" element={<Plans />} />
        <Route path="/store" element={<StoreLayout previewViewer={canViewRevenue(roles.data) ? viewer : undefined} />}>
          <Route index element={<StoreHome />} />
          <Route path="ranks" element={<RankComparison />} />
          <Route path="gems" element={<StoreGroup group="gems" />} />
          <Route path="cosmetics" element={<StoreGroup group="cosmetics" />} />
          <Route path="bundles" element={<StoreGroup group="bundles" />} />
          <Route path="seasonal" element={<StoreGroup group="seasonal" />} />
          <Route path="battle-pass" element={<BattlePass />} />
          <Route path="product/:id" element={<ProductDetail />} />
          <Route path="checkout" element={<CheckoutStatus />} />
        </Route>
        <Route path="/terms" element={<Legal page="terms" />} />
        <Route path="/refunds" element={<Legal page="refunds" />} />
        <Route path="/privacy" element={<Legal page="privacy" />} />
        <Route path="*" element={<PageUnavailable />} />
      </Routes>
    </main>
    <footer className="page-footer"><div className="shell">
      <div className="footer-row"><Link className="wordmark" to="/"><Box size={20} aria-hidden="true" />NEXUS</Link>
        <nav aria-label={t("Legal")}><Link to="/terms">{t("Terms of sale")}</Link><Link to="/refunds">{t("Refund policy")}</Link><Link to="/privacy">{t("Privacy notice")}</Link><Link to="/plans">{t("Hosting plans")}</Link>
          <a href={sourceOfferHref(import.meta.env.VITE_NEXUS_SOURCE_URL, import.meta.env.DEV)}>{t("Source code")}</a></nav>
        {mockMode && <span>{t("Local demo")}</span>}</div>
      <p>{minecraftNotice}</p>
    </div></footer>
  </>;
}
