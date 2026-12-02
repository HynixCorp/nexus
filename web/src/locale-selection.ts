export const languageNames = {
  "en-US": "English", "es-ES": "Español", "pt-BR": "Português (Brasil)", "fr-FR": "Français", "de-DE": "Deutsch",
} as const;
export type Language = keyof typeof languageNames;
export const languages = Object.keys(languageNames) as Language[];

export function supportedLanguage(tag?: string | null) {
  const primary = tag?.trim().toLowerCase().replaceAll("_", "-").split("-")[0];
  return languages.find((locale) => locale.split("-")[0] === primary);
}

/** Selects the highest-weight supported language from an HTTP Accept-Language field. */
export function negotiateLanguage(header: string): Language {
  const ranges = header.split(",").map((part) => {
    const [tag, weight] = part.trim().split(/\s*;\s*q=/i);
    return { tag, q: weight === undefined ? 1 : Number(weight) };
  }).filter(({ q }) => q > 0 && q <= 1).sort((a, b) => b.q - a.q);
  for (const { tag } of ranges) {
    const locale = supportedLanguage(tag);
    if (locale) return locale;
  }
  return "en-US";
}

export const prefixes: Record<Language, string> = {
  "en-US": "en", "es-ES": "es", "pt-BR": "pt-BR", "fr-FR": "fr", "de-DE": "de",
};

export function pathLanguage(path: string) {
  return languages.find((lang) => prefixes[lang] === path.split("/")[1]);
}

export function localizedPath(path: string, locale: Language) {
  return "/" + prefixes[locale] + (path === "/" ? "/" : path.replace(/\/+$/, ""));
}

export function legalPath(path: string) {
  return /^\/(terms|refunds|privacy)\/?$/.test(path);
}

/** Policy text is reviewed in English. Only that version is a search alternate. */
export function alternateLanguages(pageUrl: string) {
  const url = new URL(pageUrl);
  const locale = pathLanguage(url.pathname);
  const path = locale ? url.pathname.slice(1 + prefixes[locale].length) || "/" : url.pathname;
  const href = (lang: Language) => new URL(localizedPath(path, lang), url.origin).href;
  const options: Language[] = legalPath(path) ? ["en-US"] : languages;
  return [{ lang: "x-default", href: href("en-US") }, ...options.map((lang) => ({ lang, href: href(lang) }))];
}
