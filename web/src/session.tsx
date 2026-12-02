import { useLanguage } from "./language";
import { createContext, useContext, useEffect, useState, type ReactNode } from "react";
import { Navigate, useLocation } from "react-router-dom";
import { auth } from "./api";
import { useQuery } from "./hooks";
import { type WebSession } from "./gen/nexus/v1/auth_pb";

type SessionState = {
  session?: WebSession;
  microsoftEnabled: boolean;
  setSession: (session?: WebSession) => void;
  loading: boolean;
  error?: string;
  reload: () => void;
};

const SessionContext = createContext<SessionState | undefined>(undefined);

export function SessionProvider({ children }: { children: ReactNode }) {
  const query = useQuery((signal) => auth.getSession({}, { signal }), []);
  const [overridden, setOverride] = useState<{ session?: WebSession }>();
  const session = overridden ? overridden.session : query.data?.session;
  const setSession = (value?: WebSession) => setOverride({ session: value });

  useEffect(() => {
    if (!session?.expiresAt) return;
    const expiry = Number(session.expiresAt.seconds) * 1000;
    const timer = setTimeout(() => setOverride({ session: undefined }), Math.max(0, expiry - Date.now()));
    return () => clearTimeout(timer);
  }, [session]);

  return (
    <SessionContext.Provider value={{
      session, setSession, microsoftEnabled: query.data?.microsoftEnabled ?? false,
      loading: query.loading, error: query.error, reload: query.reload,
    }}>
      {children}
    </SessionContext.Provider>
  );
}

export function useSession() {
  const { t } = useLanguage();
  const value = useContext(SessionContext);
  if (!value) throw new Error(t("Session provider is missing."));
  return value;
}

export function RequirePlayer({ children }: { children: (uuid: string) => ReactNode }) {
  const { t } = useLanguage();
  const session = useSession();
  const location = useLocation();
  if (session.loading && !session.session) return <p role="status">{t("Checking your session…")}</p>;
  if (session.error && !session.session) return <div role="alert">{session.error} <button className="button" onClick={session.reload}>{t("Retry")}</button></div>;
  const uuid = session.session?.player?.uuid;
  return uuid ? children(uuid) : <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />;
}
