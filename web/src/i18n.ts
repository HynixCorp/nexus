import es from "./locales/es_ES.json" with { type: "json" };
import pt from "./locales/pt_BR.json" with { type: "json" };
import fr from "./locales/fr_FR.json" with { type: "json" };
import de from "./locales/de_DE.json" with { type: "json" };
import { negotiateLanguage, pathLanguage, supportedLanguage, type Language } from "./locale-selection.ts";

export const dictionaries: Partial<Record<Language, Record<string, string>>> = {
  "es-ES": es, "pt-BR": pt, "fr-FR": fr, "de-DE": de,
};
export const storageKey = "nexus:language";

export function deviceLanguage(): Language {
  if (typeof window === "undefined") return "en-US";
  try {
    const stored = supportedLanguage(localStorage.getItem(storageKey));
    if (stored) return stored;
  } catch { /* Storage can be disabled in private browsing. */ }
  return browserLanguage();
}

export function browserLanguage(): Language {
  const negotiated = document.cookie.match(/(?:^|;\s*)nexus_browser_locale=([a-zA-Z-]+)/)?.[1];
  return supportedLanguage(negotiated) ?? negotiateLanguage(navigator.languages.join(","));
}

let active = typeof window === "undefined" ? "en-US" as Language :
  supportedLanguage(new URLSearchParams(window.location.search).get("lang")) ?? pathLanguage(window.location.pathname) ?? deviceLanguage();
const listeners = new Set<() => void>();
export const currentLanguage = () => active;
export function setLanguage(locale: Language) {
  if (active === locale) return;
  active = locale;
  listeners.forEach((listener) => listener());
}
export function subscribeLanguage(listener: () => void) {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
}
export function translate(source: string, locale = active, values?: Record<string, string | number | bigint>): string {
  const dictionary = dictionaries[locale];
  const message = dictionary && Object.hasOwn(dictionary, source) ? dictionary[source] : source;
  if (!values) return message;
  return message.replace(/\{(\w+)\}/g, (placeholder, key: string) =>
    Object.hasOwn(values, key) ? String(values[key]) : placeholder);
}
