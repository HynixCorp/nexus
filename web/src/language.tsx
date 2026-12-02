import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import { useLocation } from "react-router-dom";
import { Languages } from "lucide-react";
import "./language.css";
import { mockMode, preferences } from "./api";
import { browserLanguage, currentLanguage, deviceLanguage, setLanguage, storageKey, subscribeLanguage, translate } from "./i18n";
import { languageNames, languages, localizedPath, pathLanguage, supportedLanguage, type Language } from "./locale-selection";

export function useLanguage() {
  const locale = useSyncExternalStore(subscribeLanguage, currentLanguage, currentLanguage);
  return { locale, t: (source: string, values?: Record<string, string | number | bigint>) => translate(source, locale, values) };
}

function changeLocalePath(pathname: string, search: string, hash: string, choice: Language) {
  const params = new URLSearchParams(search);
  params.delete("lang");
  const query = params.toString();
  window.history.replaceState(window.history.state, "", localizedPath(pathname, choice) + (query ? "?" + query : "") + hash);
  window.dispatchEvent(new PopStateEvent("popstate", { state: window.history.state }));
}

export function LanguageSwitcher({ viewer }: { viewer?: string }) {
  const { locale, t } = useLanguage();
  const { pathname, search, hash } = useLocation();
  const pathLocale = typeof window === "undefined" ? locale : pathLanguage(window.location.pathname);
  const legacyLocale = supportedLanguage(new URLSearchParams(search).get("lang"));
  const linkLanguage = legacyLocale ?? pathLocale;
  useEffect(() => {
    if (legacyLocale) changeLocalePath(pathname, search, hash, legacyLocale);
  }, [legacyLocale, pathname, search, hash]);
  const revision = useRef(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(false);

  useEffect(() => { document.documentElement.lang = locale; }, [locale]);
  useEffect(() => {
    const turn = ++revision.current;
    const abort = new AbortController();
    setError(false);
    setLanguage(linkLanguage ?? deviceLanguage());
    if (viewer && !mockMode && !linkLanguage) {
      void preferences.listPreferences({ scope: { namespace: "ui.locale", playerUuid: viewer } }, { signal: abort.signal })
        .then(({ documents }) => {
          const data = documents.find((doc) => doc.slot === 0)?.data;
          if (!data || revision.current !== turn) return;
          const value = new TextDecoder().decode(data);
          setLanguage(supportedLanguage(value) ?? (value === "auto" ? browserLanguage() : deviceLanguage()));
        }).catch(() => { /* Retain the device language when offline. */ });
    }
    return () => { ++revision.current; abort.abort(); };
  }, [viewer, linkLanguage]);

  async function choose(choice: Language) {
    ++revision.current;
    setLanguage(choice);
    try { localStorage.setItem(storageKey, choice); } catch { /* Still available for this tab. */ }
    setError(false);
    changeLocalePath(pathname, search, hash, choice);
    if (!viewer || mockMode) return;
    const scope = { namespace: "ui.locale", playerUuid: viewer };
    setBusy(true);
    try {
      const { documents } = await preferences.listPreferences({ scope });
      await preferences.putPreference({ scope, slot: 0, expectedVersion: documents.find((d) => d.slot === 0)?.version ?? 0n,
        data: new TextEncoder().encode(choice.replace("-", "_")) });
    } catch {
      setError(true);
    } finally {
      setBusy(false);
    }
  }

  return <><label className="language-picker">
    <Languages size={17} aria-hidden="true" /><span aria-hidden="true">{locale.slice(0, 2).toUpperCase()}</span>
    <select aria-label={t("Language")} value={locale} disabled={busy}
      onChange={(event) => void choose(event.target.value as Language)}>
      {languages.map((lang) => <option lang={lang} value={lang} key={lang}>{languageNames[lang]}</option>)}
    </select>
  </label>{error && <small role="status">{t("Language saved on this device. Account sync failed.")}</small>}</>;
}
