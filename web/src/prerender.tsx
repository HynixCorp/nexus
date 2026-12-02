import { renderToString } from "react-dom/server";
import { StaticRouter } from "react-router-dom";
import { App } from "./main";
import { SessionProvider } from "./session";
import { setLanguage } from "./i18n";
import { languages, localizedPath, prefixes } from "./locale-selection";
import { discoveryFiles, escapeHtml, headMarkup, pageMetadata, productMetadata, publicPaths, siteOrigin } from "./seo";
import { snapshot, snapshotTime } from "./catalog-snapshot";
import shareImage from "./assets/nexus-valley.webp";

export function* staticFiles(shell: string) {
  const origin = siteOrigin(import.meta.env.VITE_NEXUS_SITE_URL);
  const products = new Map(snapshot.products.map((product) => ["/store/product/" + product.id, product]));
  const paths = [...publicPaths, ...products.keys()];
  for (const locale of languages) {
    // renderToString is synchronous. No request or user state enters the build.
    setLanguage(locale);
    const bases = locale === "en-US" ? ["", "/en"] : ["/" + prefixes[locale]];
    for (const base of bases) {
      const dynamic = ["/players", "/guilds", "/tournaments", "/store/product"];
      for (const path of [...paths, ...dynamic.map((root) => root + "/__detail__")]) {
        const url = base ? localizedPath(path, locale) : path;
        const product = products.get(path);
        const meta = product ? productMetadata(product, locale, snapshotTime) : pageMetadata(path, locale);
        const root = renderToString(<StaticRouter basename={base || "/"} location={url}>
          <SessionProvider><App /></SessionProvider></StaticRouter>);
        const wildcard = path.endsWith("/__detail__");
        const dir = wildcard ? url.slice(0, url.lastIndexOf("/")) : url;
        const marker = wildcard ? `data-dynamic="${escapeHtml(dir)}"` : `data-path="${escapeHtml(url.replace(/\/+$/, "") || "/")}"`;
        const preload = path === "/" || path === "/store" ? `\n<link rel="preload" as="image" fetchpriority="high" href="${escapeHtml(shareImage)}">` : "";
        const html = shell.replace('<html lang="en">', `<html lang="${locale}">`)
          .replace("<!-- nexus-page-head -->", () => headMarkup(path, meta, origin, locale, shareImage) + preload)
          .replace('<div id="root"><!-- nexus-intro -->', () => `<div id="root" ${marker}>${root}`);
        yield [dir.replace(/^\/|\/$/g, "") + (wildcard ? "/detail.html" : "/index.html"), html];
      }
    }
  }
  const indexable = paths.filter((path) => {
    const product = products.get(path);
    return !product || productMetadata(product, "en-US", snapshotTime).indexable;
  });
  const { maps, robots, sitemap } = discoveryFiles(origin, indexable);
  yield ["spa.html", shell.replace("<!-- nexus-page-head -->", () => headMarkup("/fallback", pageMetadata("/fallback"), origin))];
  yield ["robots.txt", robots];
  if (sitemap) yield ["sitemap.xml", sitemap];
  yield* Object.entries(maps);
}
