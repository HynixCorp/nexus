import { useEffect } from "react";
import { useLocation } from "react-router-dom";
import shareImage from "./assets/nexus-valley.webp";
import { metadataFields, pageMetadata, siteOrigin, type PageMetadata } from "./seo";

export function usePageMetadata(override?: PageMetadata, enabled = true) {
  const { pathname } = useLocation();
  const { title, description, indexable } = override ?? pageMetadata(pathname);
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
    const canonical = document.head.querySelector<HTMLLinkElement>('link[rel="canonical"]');
    if (indexable && fields.url) {
      const link = canonical ?? document.createElement("link");
      link.rel = "canonical";
      link.href = fields.url;
      if (!link.isConnected) document.head.append(link);
    } else canonical?.remove();
  }, [pathname, title, description, indexable, enabled]);
}
