import { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter, Link, NavLink, Route, Routes, useLocation, useNavigate } from "react-router-dom";
import { Box, LogOut, Moon, Sun } from "lucide-react";
import { auth, mockMode, players } from "./api";
import { Notice } from "./components";
import { CreateServer } from "./create";
import { canAdministerRoles } from "./hosting";
import { useAction, useQuery } from "./hooks";
import { Login, MicrosoftCallback } from "./login";
import { MyServers } from "./owned";
import { Leaderboards, Plans, Profile } from "./profile";
import { Browse, Landing } from "./public";
import { RequirePlayer, SessionProvider, useSession } from "./session";
import { ServerSettings } from "./settings";
import { Staff } from "./staff";
import "./styles.css";

const routeTitles: Record<string, string> = {
  "/": "Nexus Minecraft Network", "/browse": "Browse servers", "/servers": "My servers",
  "/servers/new": "Create a server", "/plans": "Hosting plans", "/profile": "Player profile",
  "/leaderboards": "Leaderboards", "/login": "Sign in", "/auth/microsoft/callback": "Microsoft sign-in",
  "/staff": "Staff",
};

function initialTheme() {
  try {
    const stored = localStorage.getItem("nexus:theme");
    if (stored === "dark" || stored === "light") return stored;
  } catch { /* Use the system preference. */ }
  return window.matchMedia("(prefers-color-scheme: light)").matches ? "light" : "dark";
}

function App() {
  const [theme, setTheme] = useState(initialTheme);
  const location = useLocation();
  const previousPath = useRef(location.pathname);
  const navigate = useNavigate();
  const session = useSession();
  const action = useAction();
  // The Staff link exists only for players who can grant roles. The page and the API check the roles again.
  const viewer = session.session?.player?.uuid;
  const roles = useQuery(async (signal) => viewer ? (await players.getProfile({ uuid: viewer }, { signal })).profile?.roles ?? [] : [], [viewer]);

  useEffect(() => {
    document.documentElement.dataset.theme = theme;
    try { localStorage.setItem("nexus:theme", theme); } catch { /* Theme remains set for this tab. */ }
  }, [theme]);

  useEffect(() => {
    const title = routeTitles[location.pathname] ?? (location.pathname.startsWith("/servers/") ? "Server settings" : "Page unavailable");
    document.title = location.pathname === "/" ? title : `${title} · Nexus`;
    if (previousPath.current !== location.pathname) {
      document.getElementById("main")?.focus({ preventScroll: true });
      window.scrollTo(0, 0);
      previousPath.current = location.pathname;
    }
  }, [location.pathname]);

  return <>
    <a className="skip-link" href="#main">Skip to content</a>
    <header className="topbar">
      <div className="shell nav-shell">
        <Link className="wordmark" to="/" aria-label="Nexus home"><span><Box size={21} strokeWidth={2.4} /></span>NEXUS</Link>
        <nav className="nav-links" aria-label="Main navigation">
          <NavLink to="/browse">Explore</NavLink><NavLink to="/servers">My servers</NavLink>
          <NavLink to="/leaderboards">Leaderboards</NavLink><NavLink to="/plans">Plans</NavLink>
          {canAdministerRoles(roles.data) && <NavLink to="/staff">Staff</NavLink>}
        </nav>
        <div className="nav-actions">
          <button className="icon-button theme-button" aria-label={theme === "dark" ? "Use light theme" : "Use dark theme"} onClick={() => setTheme(theme === "dark" ? "light" : "dark")}>
            {theme === "dark" ? <Sun size={20} /> : <Moon size={19} />}
          </button>
          {session.session?.player ? <>
            <NavLink className="account" to="/profile"><span aria-hidden="true">{session.session.player.name.charAt(0).toUpperCase()}</span>{session.session.player.name}</NavLink>
            <button className="icon-button theme-button" aria-label="Sign out" title="Sign out" disabled={action.busy} onClick={() => void action.run(async () => {
              await auth.logout({});
              session.setSession(undefined);
              navigate("/");
            })}><LogOut size={18} /></button>
          </> : <Link className="button nav-signin" to="/login">Sign in</Link>}
        </div>
      </div>
    </header>
    <main id="main" className="shell content" tabIndex={-1}>
      <Notice>{action.error}</Notice>
      <Routes>
        <Route index element={<Landing />} />
        <Route path="/browse" element={<Browse />} />
        <Route path="/login" element={<Login />} />
        <Route path="/auth/microsoft/callback" element={<MicrosoftCallback />} />
        <Route path="/servers" element={<RequirePlayer>{(uuid) => <MyServers uuid={uuid} />}</RequirePlayer>} />
        <Route path="/servers/new" element={<RequirePlayer>{(uuid) => <CreateServer uuid={uuid} />}</RequirePlayer>} />
        <Route path="/servers/:id" element={<RequirePlayer>{(uuid) => <ServerSettings uuid={uuid} />}</RequirePlayer>} />
        <Route path="/profile" element={<RequirePlayer>{(uuid) => <Profile uuid={uuid} />}</RequirePlayer>} />
        <Route path="/staff" element={<RequirePlayer>{(uuid) => <Staff uuid={uuid} />}</RequirePlayer>} />
        <Route path="/leaderboards" element={<Leaderboards />} />
        <Route path="/plans" element={<Plans />} />
        <Route path="*" element={<section className="card empty"><h1>Page unavailable</h1><Link className="button" to="/">Return home</Link></section>} />
      </Routes>
    </main>
    <footer className="page-footer"><div className="shell"><Link className="wordmark" to="/"><Box size={20} />NEXUS</Link><span>{mockMode ? "Local demo · seeded data" : "Minecraft Java network"}</span></div></footer>
  </>;
}

document.documentElement.dataset.theme = initialTheme();
createRoot(document.getElementById("root")!).render(<BrowserRouter><SessionProvider><App /></SessionProvider></BrowserRouter>);
