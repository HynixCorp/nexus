import assert from "node:assert/strict";
import { test } from "node:test";
import { discoveryFiles, headMarkup, metadataFields, pageMetadata, siteOrigin } from "./seo.ts";

const origin = "https://nexus.example";

test("public pages render canonical titles, descriptions and Open Graph metadata", () => {
  const path = "/leaderboards/skywars";
  const page = pageMetadata(path);
  const html = headMarkup(path, page, origin);
  assert.match(html, /<title>SkyWars leaderboard · Nexus<\/title>/);
  assert.match(html, /<meta name="description" content="Compare SkyWars game stats/);
  assert.match(html, /<meta property="og:url" content="https:\/\/nexus\.example\/en\/leaderboards\/skywars">/);
  assert.match(html, /<link rel="canonical" href="https:\/\/nexus\.example\/en\/leaderboards\/skywars">/);
  assert.match(headMarkup("/store/product/demo", { title: 'Name </title> & "quote"', description: "<script>" }, origin), /Name &lt;\/title&gt; &amp; &quot;quote&quot;/);
});

test("private and unknown routes have no canonical link and are noindex", () => {
  for (const path of ["/admin/revenue", "/account/purchases", "/servers/demo", "/auth/microsoft/callback", "/players/unverified", "/unknown"]) {
    const page = pageMetadata(path);
    assert.equal(metadataFields(path, page, origin).robots, "noindex,follow");
    assert.doesNotMatch(headMarkup(path, page, origin), /rel="canonical"/);
  }
});

test("sitemap contains canonical public routes and excludes account and dynamic profile URLs", () => {
  const { sitemap, maps, robots } = discoveryFiles(siteOrigin(origin + "/"));
  assert.ok(sitemap);
  for (const path of ["/store", "/store/battle-pass", "/games", "/browse", "/guilds", "/leaderboards/bedwars"]) {
    assert.ok(maps["sitemaps/en.xml"].includes(`<loc>${origin}/en${path}</loc>`));
  }
  assert.doesNotMatch(maps["sitemaps/en.xml"], /\/(?:admin|account|auth|checkout)(?:[</]|$)/);
  assert.match(robots, /Sitemap: https:\/\/nexus\.example\/sitemap\.xml/);
  assert.match(robots, /Disallow: \/account/);
  assert.equal(discoveryFiles().sitemap, undefined);
  assert.throws(() => siteOrigin(origin + "/some-page"), /HTTP\(S\) origin/);
});
