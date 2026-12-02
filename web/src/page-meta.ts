import { alternateLanguages } from "./locale-selection";
import { useLanguage } from "./language";
import { useEffect } from "react";
import { useLocation } from "react-router-dom";
import shareImage from "./assets/nexus-valley.webp";
import { metadataFields, pageMetadata, siteOrigin, type PageMetadata } from "./seo";

export function usePageMetadata(override?: PageMetadata, enabled = true) {
  const { locale, t } = useLanguage();
  const { pathname } = useLocation();
  const page = override ?? pageMetadata(pathname);
  const legal = /^\/(terms|refunds|privacy)\/?$/.test(pathname);
  const title = legal ? page.title : t(page.title);
  const description = legal ? page.description : t(page.description);
  const indexable = page.indexable;
  useEffect(() => {
    if (!enabled) return;
    const origin = siteOrigin(import.meta.env.VITE_NEXUS_SITE_URL) ?? window.location.origin;
    const fields = metadataFields(pathname, { title, description, indexable }, origin);
    document.title = fields.title;
    for (const [attribute, name, content] of [
      ["name", "description", description], ["name", "robots", fields.robots],
      ["property", "og:title", fields.title], ["property", "og:description", description],
      ["property", "og:url", fields.url ?? origin], ["property", "og:type", "website"], ["property", "og:site_name", "Nexus"],
      ["property", "og:image", new URL(shareImage, origin).href], ["property", "og:image:alt", "A voxel woodland valley at dusk"],
    ]) {
      const meta = document.head.querySelector(`meta[${attribute}="${name}"]`) ?? document.createElement("meta");
      meta.setAttribute(attribute, name);
      meta.setAttribute("content", content);
      if (!meta.isConnected) document.head.append(meta);
    }
    document.head.querySelectorAll('link[rel="alternate"][hreflang]').forEach((link) => link.remove());
    if (indexable && fields.url) for (const { lang, href } of alternateLanguages(fields.url)) {
      const link = document.createElement("link");
      link.rel = "alternate";
      link.hreflang = lang;
      link.href = href;
      document.head.append(link);
    }
    const canonical = document.head.querySelector<HTMLLinkElement>('link[rel="canonical"]');
    if (indexable && fields.url) {
      const link = canonical ?? document.createElement("link");
      link.rel = "canonical";
      const target = new URL(fields.url);
      if (locale !== "en-US" && !/^\/(terms|refunds|privacy)\/?$/.test(pathname)) target.searchParams.set("lang", locale);
      link.href = target.href;
      if (!link.isConnected) document.head.append(link);
    } else canonical?.remove();
  }, [pathname, title, description, indexable, enabled, locale]);
}
