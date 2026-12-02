import { defineConfig, loadEnv, type Plugin } from "vite";
import type { Connect } from "vite";
import { negotiateLanguage } from "./src/locale-selection";
import react from "@vitejs/plugin-react";
import tailwind from "@tailwindcss/vite";
import { gameCatalog } from "./src/games";
import { discoveryFiles, escapeHtml, headMarkup, pageMetadata, publicPaths, siteOrigin } from "./src/seo";

function introduction(path: string) {
  const page = pageMetadata(path);
  const navigation = '<nav class="actions" aria-label="Explore Nexus"><a class="text-link" href="/games">Games</a><a class="text-link" href="/browse">Servers</a><a class="text-link" href="/store">Store</a><a class="text-link" href="/leaderboards">Leaderboards</a></nav>';
  const games = path === "/games" ? `<div class="card-grid">${gameCatalog.map(({ name, id, pitch }) =>
    `<article class="card feature"><h2>${escapeHtml(name)}</h2><p>${escapeHtml(pitch)}</p><a href="/leaderboards/${id}">View leaderboard</a></article>`).join("")}</div>` : "";
  return `<main class="shell content static-intro"><h1>${escapeHtml(page.title)}</h1><p>${escapeHtml(page.description)}</p>${navigation}${games}</main>`;
}

const languageHeader: Connect.NextHandleFunction = (req, res, next) => {
  if (req.headers.accept?.includes("text/html")) {
    const locale = negotiateLanguage(req.headers["accept-language"] ?? "");
    res.setHeader("Set-Cookie", `nexus_browser_locale=${locale}; Path=/; SameSite=Lax`);
    res.setHeader("Vary", "Accept-Language");
  }
  next();
};

function staticPages(origin?: string): Plugin {
  const homeHead = headMarkup("/", pageMetadata("/"), origin);
  return {
    name: "nexus-static-pages",
    configureServer(server) { server.middlewares.use(languageHeader); },
    configurePreviewServer(server) { server.middlewares.use(languageHeader); },
    transformIndexHtml: {
      order: "post",
      handler: (html) => html.replace("<!-- nexus-page-head -->", homeHead),
    },
    generateBundle: {
      order: "post",
      handler(_, bundle) {
        const index = bundle["index.html"];
        if (index?.type !== "asset" || typeof index.source !== "string") return;
        const shell = index.source;
        const image = Object.keys(bundle).find((file) => /^assets\/nexus-valley-.*\.webp$/.test(file));
        const imageMeta = origin && image ? `
    <meta property="og:image" content="${escapeHtml(new URL(image, origin).href)}">
    <meta property="og:image:alt" content="A voxel woodland valley at dusk">` : "";
        function render(path: string, staticIntro = true) {
          return shell.replace(homeHead, () => headMarkup(path, pageMetadata(path), origin) + imageMeta)
            .replace("<!-- nexus-intro -->", () => staticIntro ? introduction(path) : "");
        }
        index.source = render("/");
        for (const path of publicPaths.filter((path) => path !== "/")) {
          this.emitFile({ type: "asset", fileName: `${path.slice(1)}/index.html`, source: render(path) });
        }
        this.emitFile({ type: "asset", fileName: "spa.html", source: render("/fallback", false) });
        const { robots, sitemap } = discoveryFiles(origin);
        this.emitFile({ type: "asset", fileName: "robots.txt", source: robots });
        if (sitemap) this.emitFile({ type: "asset", fileName: "sitemap.xml", source: sitemap });
      },
    },
  };
}

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), ["NEXUS_", "VITE_NEXUS_"]);
  return {
    plugins: [react(), tailwind(), staticPages(siteOrigin(env.VITE_NEXUS_SITE_URL))],
    server: {
      port: 5173,
      strictPort: true,
      proxy: {
        "^/nexus\\.v1\\.": { target: env.NEXUS_DEV_CONTROLPLANE_URL || "http://localhost:8080" },
      },
    },
  };
});
