import { alternateLanguages, languages, legalPath, localizedPath, prefixes, type Language } from "./locale-selection.ts";
import { gameCatalog } from "./games.ts";
import { translate } from "./i18n.ts";
import { availability } from "./store-model.ts";
import type { EconomyProduct } from "./gen/nexus/v1/economy_pb.ts";

export type PageMetadata = { title: string; description: string; indexable?: boolean; schema?: Record<string, unknown> };
const home = { title: "Nexus Minecraft Network", description: "Play Minecraft Java minigames, discover community servers and host your own world on Nexus.", indexable: true };

const publicPages: Record<string, PageMetadata> = {
  "/": home,
  "/browse": { title: "Browse servers", description: "Find a public Minecraft Java survival world or player-hosted minigame on Nexus." },
  "/games": { title: "Minecraft games", description: "Explore the Nexus minigame lineup, from Ultra Hardcore and SkyWars to Build Battle and Arcade." },
  "/leaderboards": { title: "Game leaderboards", description: "See daily, weekly, monthly, seasonal and lifetime Minecraft game standings on Nexus." },
  "/players": { title: "Player profiles", description: "Find public player profiles through the game leaderboards." },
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
  ...Object.fromEntries(gameCatalog.map(({ id, name, pitch }) => [`/games/${id}`, { title: name, description: pitch }])),
};

const privateTitles: Record<string, string> = {
  "/account": "Account", "/profile": "Account profile", "/servers": "My servers", "/servers/new": "Create a server",
  "/account/inventory": "Inventory", "/account/purchases": "Purchase history", "/admin/revenue": "Revenue",
  "/staff": "Staff", "/login": "Sign in", "/auth/microsoft/callback": "Microsoft sign-in", "/store/checkout": "Checkout status",
};

export function pageMetadata(pathname: string, locale: Language = "en-US"): PageMetadata {
  const path = pathname.replace(/\/+$/, "") || "/";
  const board = gameCatalog.find(({ id }) => path === "/leaderboards/" + id);
  if (board) return {
    title: translate("{game} leaderboard", locale, { game: board.name }),
    description: translate("Compare {game} game stats across time periods on Nexus.", locale, { game: board.name }),
    indexable: true,
  };
  if (Object.hasOwn(publicPages, path)) {
    const page = publicPages[path];
    return { title: translate(page.title, locale), description: translate(page.description, locale), indexable: true };
  }
  const title = privateTitles[path] ?? (path.startsWith("/servers/") ? "Server settings"
    : path.startsWith("/store/product/") ? "Store product"
    : path.startsWith("/players/") ? "Player profile"
    : path.startsWith("/tournaments/") ? "Tournament bracket"
    : path.startsWith("/guilds/") ? "Guild profile" : "Page unavailable");
  return { title: translate(title, locale), description: translate("Explore the Nexus Minecraft Java network.", locale), indexable: false };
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

export function productMetadata(product: EconomyProduct, locale: Language, at?: Date): PageMetadata {
  const title = product.displayName + " · " + translate("Store", locale);
  const description = translate("Explore {product} in the Nexus Store. View pricing and purchase options.", locale, { product: product.displayName });
  const money = product.price?.realMoney;
  const schema: Record<string, unknown> = { "@type": "Product", name: product.displayName, sku: product.id, description };
  if (money && /^[a-z]{3}$/i.test(money.currency) && money.amountMinor > 0n) {
    const currency = money.currency.toUpperCase();
    const digits = new Intl.NumberFormat("en", { style: "currency", currency }).resolvedOptions().maximumFractionDigits ?? 0;
    const minor = String(money.amountMinor).padStart(digits + 1, "0");
    const price = digits ? minor.slice(0, -digits) + "." + minor.slice(-digits) : minor;
    schema.offers = { "@type": "Offer", price, priceCurrency: currency,
      ...(product.price?.monthlySubscription ? { priceSpecification: {
        "@type": "UnitPriceSpecification", price, priceCurrency: currency, billingDuration: "P1M",
      } } : {}),
    };
  }
  return { title, description, indexable: availability(product, at) === "available", schema };
}

export function metadataFields(path: string, page: PageMetadata, origin?: string, locale: Language = "en-US") {
  const title = path === "/" ? page.title : `${page.title} · Nexus`;
  const url = origin && page.indexable ? new URL(localizedPath(path, legalPath(path) ? "en-US" : locale), origin).href : undefined;
  return { title, url, description: page.description, robots: page.indexable ? "index,follow" : "noindex,follow" };
}

export function headMarkup(path: string, page: PageMetadata, origin?: string, locale: Language = "en-US", image?: string) {
  const { title, description, robots, url } = metadataFields(path, page, origin, locale);
  const imageUrl = origin && image ? new URL(image, origin).href : undefined;
  const tags = [
    `<title>${escapeHtml(title)}</title>`,
    ...Object.entries({ description, robots, "twitter:card": imageUrl ? "summary_large_image" : "summary",
      "twitter:title": title, "twitter:description": description, ...(imageUrl && { "twitter:image": imageUrl }) })
      .map(([name, value]) => `<meta name="${name}" content="${escapeHtml(value)}">`),
    ...Object.entries({ title, description, type: page.schema?.["@type"] === "Product" ? "product" : "website",
      locale: locale.replace("-", "_"), site_name: "Nexus", ...(url && { url }), ...(imageUrl && { image: imageUrl }) })
      .map(([name, value]) => `<meta property="og:${name}" content="${escapeHtml(value)}">`),
  ];
  if (url) {
    tags.push(`<link rel="canonical" href="${escapeHtml(url)}">`);
    for (const { lang, href } of alternateLanguages(url)) {
      tags.push(`<link rel="alternate" hreflang="${lang}" href="${escapeHtml(href)}">`);
    }
  }
  const schema = page.schema ?? (path === "/" ? { "@graph": [
    { "@type": "Organization", name: "Nexus", url: origin },
    { "@type": "VideoGame", name: "Nexus Minecraft Network", gamePlatform: "Minecraft Java Edition", description, url },
  ] } : path.startsWith("/games/") && page.indexable ? { "@type": "VideoGame", name: page.title, gamePlatform: "Minecraft Java Edition", description, url } : undefined);
  if (schema && page.indexable) {
    const json = JSON.stringify({ "@context": "https://schema.org", ...schema }).replaceAll("<", "\\u003c");
    tags.push(`<script type="application/ld+json">${json}</script>`);
  }
  return tags.join("\n    ");
}

export const publicPaths = [...Object.keys(publicPages), ...gameCatalog.map(({ id }) => "/leaderboards/" + id)];
const privateRoots = ["/account", "/profile", "/servers", "/staff", "/admin", "/login", "/auth", "/store/checkout"];

export function discoveryFiles(origin?: string, paths = publicPaths) {
  const robots = ["User-agent: *", ...["", ...Object.values(prefixes).map((prefix) => "/" + prefix)]
    .flatMap((prefix) => privateRoots.map((path) => `Disallow: ${prefix}${path}`))];
  const maps: Record<string, string> = {};
  if (!origin) return { robots: robots.join("\n") + "\n", maps };
  const xml = (tag: string, entries: string[]) => ['<?xml version="1.0" encoding="UTF-8"?>',
    `<${tag} xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">`, ...entries, `</${tag}>`, ""].join("\n");
  const index = languages.map((locale) => {
    const file = `sitemaps/${prefixes[locale]}.xml`;
    maps[file] = xml("urlset", paths.filter((path) => locale === "en-US" || !legalPath(path)).map((path) =>
      `  <url><loc>${escapeHtml(origin + localizedPath(path, locale))}</loc></url>`));
    return `  <sitemap><loc>${escapeHtml(origin + "/" + file)}</loc></sitemap>`;
  });
  return { robots: [...robots, `Sitemap: ${origin}/sitemap.xml`].join("\n") + "\n", maps, sitemap: xml("sitemapindex", index) };
}
