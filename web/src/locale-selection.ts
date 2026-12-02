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

/** Only indexable public pages have language alternatives. Legal copy is reviewed in English. */
export function alternateLanguages(pageUrl: string) {
  const url = new URL(pageUrl);
  url.search = "";
  url.hash = "";
  const options = /^\/(terms|refunds|privacy)\/?$/.test(url.pathname) ? ["en-US"] : languages;
  return [{ lang: "x-default", href: url.href }, ...options.map((lang) => {
    const link = new URL(url);
    link.searchParams.set("lang", lang);
    return { lang, href: link.href };
  })];
}
