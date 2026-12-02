import { alternateLanguages } from "./locale-selection.ts";
import { gameCatalog } from "./games.ts";

export type PageMetadata = { title: string; description: string; indexable?: boolean };
const home = { title: "Nexus Minecraft Network", description: "Play Minecraft Java minigames, discover community servers and host your own world on Nexus.", indexable: true };

const publicPages: Record<string, PageMetadata> = {
  "/": home,
  "/browse": { title: "Browse servers", description: "Find a public Minecraft Java survival world or player-hosted minigame on Nexus." },
  "/games": { title: "Minecraft games", description: "Explore the Nexus minigame lineup, from Ultra Hardcore and SkyWars to Build Battle and Arcade." },
  "/leaderboards": { title: "Game leaderboards", description: "See daily, weekly, monthly, seasonal and lifetime Minecraft game standings on Nexus." },
  "/guilds": { title: "Guilds", description: "Explore the Nexus guild standings and discover Minecraft communities on the network." },
  "/tournaments": { title: "Tournaments", description: "Find Nexus cups, register your entry and follow tournament brackets." },
  "/events": { title: "Events calendar", description: "See upcoming Nexus events, featured modes and community goals." },
  "/plans": { title: "Hosting plans", description: "Compare Nexus Minecraft Java hosting plans, server slots and custom domains." },
  "/store": { title: "Store", description: "Explore supporter ranks, fixed cosmetic bundles, gems and the Nexus Battle Pass." },
  "/store/ranks": { title: "Supporter ranks", description: "Compare Nexus supporter prices, cosmetic perks and hosting conveniences." },
  "/store/gems": { title: "Gem packs", description: "Compare fixed Nexus gem packs and prices before you buy." },
  "/store/cosmetics": { title: "Cosmetics gallery", description: "Find your next victory effect, cage, pet, trail or chat color on Nexus." },
  "/store/bundles": { title: "Cosmetic bundles", description: "See the exact cosmetics and prices in each Nexus store bundle." },
  "/store/seasonal": { title: "Seasonal store", description: "Browse limited-time Nexus offers and upcoming cosmetics." },
  "/store/battle-pass": { title: "Season 1 Battle Pass", description: "Explore the free and premium reward tracks for the first Nexus Battle Pass." },
  "/terms": { title: "Terms of sale", description: "Read the terms for Nexus store purchases, gifts and subscriptions." },
  "/refunds": { title: "Refund policy", description: "Learn how to request help with a Nexus payment, refund or delivery issue." },
  "/privacy": { title: "Privacy notice", description: "Learn how Nexus uses Minecraft account, gameplay and payment data." },
  ...Object.fromEntries(gameCatalog.map(({ id, name }) => [`/leaderboards/${id}`, {
    title: `${name} leaderboard`, description: `Compare ${name} game stats across time periods on Nexus.`,
  }])),
};

const privateTitles: Record<string, string> = {
  "/account": "Account", "/profile": "Account profile", "/servers": "My servers", "/servers/new": "Create a server",
  "/account/inventory": "Inventory", "/account/purchases": "Purchase history", "/admin/revenue": "Revenue",
  "/staff": "Staff", "/login": "Sign in", "/auth/microsoft/callback": "Microsoft sign-in", "/store/checkout": "Checkout status",
};

export function pageMetadata(pathname: string): PageMetadata {
  const path = pathname.replace(/\/+$/, "") || "/";
  if (Object.hasOwn(publicPages, path)) return { ...publicPages[path], indexable: true };
  const title = privateTitles[path] ?? (path.startsWith("/servers/") ? "Server settings"
    : path.startsWith("/store/product/") ? "Store product"
    : path.startsWith("/players/") ? "Player profile"
    : path.startsWith("/tournaments/") ? "Tournament bracket"
    : path.startsWith("/guilds/") ? "Guild profile" : "Page unavailable");
  return { title, description: "Explore the Nexus Minecraft Java network.", indexable: false };
}

export function siteOrigin(value: string | undefined) {
  if (!value) return undefined;
  const url = new URL(value);
  if (!["https:", "http:"].includes(url.protocol) || url.href !== `${url.origin}/`) {
    throw new Error("VITE_NEXUS_SITE_URL must be an HTTP(S) origin.");
  }
  return url.origin;
}

export function escapeHtml(value: string) {
  return value.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;").replace(/'/g, "&#39;");
}

export function metadataFields(path: string, page: PageMetadata, origin?: string) {
  const title = path === "/" ? page.title : `${page.title} · Nexus`;
  const canonical = origin ? new URL(origin) : undefined;
  if (canonical) canonical.pathname = path.replace(/\/+$/, "") || "/";
  const url = canonical?.href;
  return { title, url, description: page.description, robots: page.indexable ? "index,follow" : "noindex,follow" };
}

export function headMarkup(path: string, page: PageMetadata, origin?: string) {
  const { title, description, robots, url } = metadataFields(path, page, origin);
  const tags = [
    `<title>${escapeHtml(title)}</title>`,
    ...Object.entries({ description, robots }).map(([name, value]) => `<meta name="${name}" content="${escapeHtml(value)}">`),
    ...Object.entries({ title, description, type: "website", site_name: "Nexus", ...(url ? { url } : {}) })
      .map(([property, value]) => `<meta property="og:${property}" content="${escapeHtml(value)}">`),
  ];
  if (url && page.indexable) tags.push(`<link rel="canonical" href="${escapeHtml(url)}">`);
  if (url && page.indexable) for (const { lang, href } of alternateLanguages(url)) {
    tags.push(`<link rel="alternate" hreflang="${lang}" href="${escapeHtml(href)}">`);
  }
  return tags.join("\n    ");
}

export const publicPaths = Object.keys(publicPages);
const privateRoots = ["/account", "/profile", "/servers", "/staff", "/admin", "/login", "/auth", "/store/checkout"];

export function discoveryFiles(origin?: string) {
  const robots = ["User-agent: *", ...privateRoots.map((path) => `Disallow: ${path}`)];
  if (!origin) return { robots: robots.join("\n") + "\n" };
  const urls = publicPaths.map((path) => `  <url><loc>${escapeHtml(new URL(path, origin).href)}</loc></url>`);
  return {
    robots: [...robots, `Sitemap: ${origin}/sitemap.xml`].join("\n") + "\n",
    sitemap: ['<?xml version="1.0" encoding="UTF-8"?>', '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">', ...urls, "</urlset>", ""].join("\n"),
  };
}
