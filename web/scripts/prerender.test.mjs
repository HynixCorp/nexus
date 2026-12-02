import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { promisify } from "node:util";
import { JSDOM } from "jsdom";
import { languages, prefixes } from "../src/locale-selection.ts";
import { pageMetadata } from "../src/seo.ts";

const exec = promisify(execFile);
const origin = "https://nexus.example";
const locations = (xml) => [...xml.querySelectorAll("loc")].map((node) => node.textContent);
test("the production HTML, sitemap index and hydrated routes agree", async () => {
  const dir = await mkdtemp(join(tmpdir(), "nexus-static-test-"));
  const read = (path) => readFile(join(dir, path), "utf8");
  const xml = async (file) => new JSDOM(await read(file), { contentType: "application/xml" }).window.document;
  try {
    await exec(process.execPath, ["scripts/build.mjs", dir], { env: { ...process.env, VITE_NEXUS_SITE_URL: origin } });
    const index = await xml("sitemap.xml");
    assert.equal(index.documentElement.localName, "sitemapindex");
    assert.deepEqual(locations(index), languages.map((locale) => origin + "/sitemaps/" + prefixes[locale] + ".xml"));
    assert.ok((await read("robots.txt")).includes("Sitemap: " + origin + "/sitemap.xml"));
    for (const locale of languages) {
      const base = "/" + prefixes[locale];
      const urls = locations(await xml("sitemaps" + base + ".xml"));
      assert.equal(new Set(urls).size, urls.length);
      for (const url of urls) {
        assert.ok(url.startsWith(origin + base + "/"));
        const html = await read(new URL(url).pathname + "/index.html");
        assert.ok(html.includes(`<html lang="${locale}">`));
        assert.ok(html.includes(`rel="canonical" href="${url}"`));
        assert.ok(html.includes('name="robots" content="index,follow"'));
      }
      for (const path of ["/", "/games", "/games/uhc", "/store/product/gems-500", "/store/battle-pass", "/tournaments", "/players", "/guilds", "/leaderboards/uhc"]) {
        assert.ok(urls.includes(origin + base + path));
      }
      const doc = new JSDOM(await read(base + "/games/index.html")).window.document;
      assert.equal(doc.querySelector("h1").textContent, pageMetadata("/games", locale).title);
      assert.equal(doc.querySelector('meta[name="twitter:description"]').content, pageMetadata("/games", locale).description);
      assert.equal(doc.querySelector('meta[property="og:title"]').content, doc.title);
      for (const lang of languages) assert.equal(doc.querySelector(`link[hreflang="${lang}"]`).href, origin + "/" + prefixes[lang] + "/games");
      assert.equal(doc.querySelector('link[hreflang="x-default"]').href, origin + "/en/games");
      const legal = new JSDOM(await read(base + "/privacy/index.html")).window.document;
      assert.equal(legal.querySelector("article").lang, "en");
      assert.equal(legal.querySelector('link[rel="canonical"]').href, origin + "/en/privacy");
      assert.equal(urls.includes(origin + base + "/privacy"), locale === "en-US");
    }
    const product = new JSDOM(await read("/es/store/product/gems-500/index.html")).window.document;
    const data = JSON.parse(product.querySelector('script[type="application/ld+json"]').textContent);
    assert.deepEqual(data.offers, { "@type": "Offer", priceCurrency: "USD", price: "4.99" });
    assert.ok(product.querySelector("main").textContent.includes("USD"));
    for (const [file, path] of [
      ["en/index.html", "/en/"], ["es/store/product/gems-500/index.html", "/es/store/product/gems-500"],
      ["pt-BR/games/index.html", "/pt-BR/games"], ["fr/players/detail.html", "/fr/players/example"],
      ["de/leaderboards/uhc/index.html", "/de/leaderboards/uhc"],
    ]) await exec(process.execPath, ["scripts/hydrate.mjs", dir, file, path]);
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});
