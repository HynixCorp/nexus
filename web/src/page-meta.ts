import { useEffect } from "react";
import { useLocation } from "react-router-dom";
import { useLanguage } from "./language";
import shareImage from "./assets/nexus-valley.webp";
import { headMarkup, pageMetadata, siteOrigin, type PageMetadata } from "./seo";

export function usePageMetadata(override?: PageMetadata, enabled = true) {
  const { locale } = useLanguage();
  const { pathname } = useLocation();
  const path = pathname.replace(/\/+$/, "") || "/";
  const origin = siteOrigin(import.meta.env.VITE_NEXUS_SITE_URL) ?? (typeof window !== "undefined" ? window.location.origin : undefined);
  const markup = enabled ? headMarkup(path, override ?? pageMetadata(path, locale), origin, locale, shareImage) : "";
  useEffect(() => {
    if (!markup) return;
    const content = document.createElement("template");
    content.innerHTML = markup;
    const selector = 'title,meta[name="description"],meta[name="robots"],meta[name^="twitter:"],meta[property^="og:"],link[rel="canonical"],link[hreflang],script[type="application/ld+json"]';
    document.head.querySelectorAll(selector).forEach((node) => node.remove());
    document.head.append(content.content);
  }, [markup]);
}
