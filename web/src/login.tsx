import { useEffect, useState } from "react";
import { Link, Navigate, useLocation, useNavigate } from "react-router-dom";
import { ArrowRight, KeyRound } from "lucide-react";
import { auth, mockMode } from "./api";
import { Notice } from "./components";
import { useAction } from "./hooks";
import { useSession } from "./session";

const defaultDestination = "/account";

function intendedPage(candidate: unknown) {
  return typeof candidate === "string" && /^\/(?:account|servers|profile|plans|store|guilds|admin|staff)(?:[/?]|$)/.test(candidate)
    ? candidate : defaultDestination;
}

export function Login() {
  const location = useLocation();
  const session = useSession();
  const action = useAction();
  const [code, setCode] = useState("");
  const destination = intendedPage(location.state?.from);
  if (session.session) return <Navigate to={destination} replace />;
  return (
    <section className="card login-card">
      <span className="server-icon"><KeyRound size={23} /></span>
      <h1>Sign in to Nexus</h1>
      <p className="muted">Use the Microsoft account that owns your Minecraft Java Edition profile.</p>
      <Notice>{session.error && <>{session.error} <button className="text-link" onClick={session.reload}>Retry</button></>}</Notice>
      <Notice>{action.error}</Notice>
      {session.loading && <p role="status">Checking sign-in options…</p>}
      {session.microsoftEnabled && <button className="button primary full" disabled={action.busy} onClick={() => void action.run(async () => {
        const result = await auth.beginMicrosoftLogin({});
        if (!result.authorizationUrl) throw new Error("Microsoft sign-in could not start.");
        try { sessionStorage.setItem("nexus:return", destination); } catch { /* Callback falls back to the account page. */ }
        window.location.assign(result.authorizationUrl);
      })}>Sign in with Microsoft <ArrowRight size={16} /></button>}
      <form className="form-stack link-code" onSubmit={(event) => {
        event.preventDefault();
        void action.run(async () => {
          const response = await auth.redeemLinkCode({ code });
          session.setSession(response.session);
        });
      }}>
        <div><h2>Sign in with a link code</h2><p className="muted">Run <code>/link</code> in the Nexus lobby, then enter your six-character code.{mockMode && <> Demo code <code>NEXUS7</code>.</>}</p></div>
        <label>Link code<input autoCapitalize="none" autoCorrect="off" autoComplete="one-time-code" value={code} onChange={(event) => setCode(event.target.value.toUpperCase())} className="code-input" required maxLength={6} minLength={6} spellCheck={false} /></label>
        <button className="button full" disabled={action.busy || code.length !== 6}>{action.busy ? "Please wait…" : "Redeem code"}</button>
      </form>
    </section>
  );
}

export function MicrosoftCallback() {
  const session = useSession();
  const navigate = useNavigate();
  const action = useAction();
  useEffect(() => {
    const values = new URLSearchParams(window.location.search);
    window.history.replaceState(window.history.state, "", window.location.pathname);
    void action.run(async () => {
      if (values.has("error")) throw new Error("Microsoft sign-in was canceled or denied.");
      const code = values.get("code") ?? "";
      const state = values.get("state") ?? "";
      if (!code || !state) throw new Error("This sign-in link is incomplete.");
      const { session: next } = await auth.completeMicrosoftLogin({ code, state });
      if (!next?.player) throw new Error("Nexus could not start your session.");
      session.setSession(next);
      let destination: string | null = null;
      try {
        destination = sessionStorage.getItem("nexus:return");
        sessionStorage.removeItem("nexus:return");
      } catch { /* The account page is the default. */ }
      navigate(intendedPage(destination), { replace: true });
    });
  }, []);

  return <section className="card login-card"><h1>Microsoft sign-in</h1>{action.error
    ? <><Notice>{action.error}</Notice><Link className="button" to="/login" replace>Back to sign in</Link></>
    : <p role="status">Checking your Minecraft profile…</p>}</section>;
}
