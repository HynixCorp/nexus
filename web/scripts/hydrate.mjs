// Exercise the production bundle in an isolated browser DOM. Keep RPCs pending
// so a response cannot hide a hydration mismatch by replacing the first screen.
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { JSDOM } from "jsdom";

const [dir, file, path, scenario] = process.argv.slice(2);
const dom = new JSDOM(await readFile(join(dir, file), "utf8"), { url: "https://nexus.example" + path, pretendToBeVisual: true });
const { window } = dom;
for (const key of ["window", "document", "history", "location", "navigator", "MutationObserver", "localStorage", "sessionStorage", "PopStateEvent"]) {
  Object.defineProperty(globalThis, key, { configurable: true, value: window[key] });
}
window.matchMedia = () => ({ matches: true });
const catalogRequests = [];
const purchases = [];
const player = { uuid: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", name: "Alice" };
const cosmetic = {
  id: "ember-burst", displayName: "Ember Burst", kind: "ECONOMY_PRODUCT_KIND_COSMETIC",
  slot: "kill_effect", price: { coins: "150" },
};
globalThis.fetch = window.fetch = async (input, init) => {
  if (!scenario) return new Promise(() => {});
  const method = new URL(input).pathname.split("/").at(-1);
  let result = {};
  switch (method) {
    case "GetSession":
      result = { session: { player } };
      break;
    case "GetProfile":
      result = { profile: { ...player, roles: [scenario === "preview" ? "admin" : "player"] } };
      break;
    case "ListCatalog": {
      const request = await new Response(init.body).json();
      catalogRequests.push(request);
      if (request.includeUnavailable && scenario !== "preview") {
        return Response.json({ code: "permission_denied", message: "Admin catalogue only" }, { status: 403 });
      }
      const products = [cosmetic];
      if (request.includeUnavailable) {
        products.push({ ...cosmetic, id: "upcoming", displayName: "Upcoming preview", availableFrom: "2099-01-01T00:00:00Z" });
      }
      result = { products };
      break;
    }
    case "GetWallet":
      result = { wallet: { coins: "500" } };
      break;
    case "PurchaseProduct":
      purchases.push(await new Response(init.body).json());
      break;
    case "GetInventory":
      result = { items: [{ itemId: cosmetic.id, slot: cosmetic.slot }] };
      break;
    case "GetLoadout":
      result = { loadout: { equipped: {} } };
      break;
  }
  return Response.json(result);
};
const errors = [];
window.addEventListener("error", (event) => errors.push(event.message));
console.error = (...args) => errors.push(args.join(" "));
const main = document.querySelector("main");
const script = document.querySelector('script[type="module"]').getAttribute("src");
const initialTitle = document.title;
const initialHead = document.querySelector("title");
await import(pathToFileURL(join(dir, script)));
async function until(predicate) {
  for (let i = 0; i < 200 && !predicate(); i++) await new Promise((resolve) => setTimeout(resolve, 10));
  assert.ok(predicate(), errors.join("\n") || document.querySelector("main")?.textContent || "Hydration effect did not run");
}
if (scenario) {
  if (scenario === "checkout") {
    const submit = () => document.querySelector(".purchase-form button[type=submit], .purchase-form button:last-child");
    await until(() => submit()?.disabled === false);
    submit().click();
    await until(() => document.querySelector(".purchase-form [role=status]")?.textContent.includes("Purchase complete."));
    assert.equal(purchases.length, 1);
    assert.equal(purchases[0].productId, cosmetic.id);
  } else if (scenario === "inventory") {
    await until(() => document.querySelector('button[aria-label="Equip Ember Burst"]'));
  } else {
    const toggle = () => document.querySelector('label:has(input[type=checkbox]) input');
    const upcoming = () => document.querySelector('a[href="/store/product/upcoming"]');
    await until(() => toggle() && catalogRequests.length === 1);
    assert.ok(!upcoming());
    toggle().click();
    await until(upcoming);
    toggle().click();
    await until(() => catalogRequests.length === 3 && !upcoming());
  }
  assert.deepEqual(catalogRequests, scenario === "preview" ? [{}, { includeUnavailable: true }, {}] : [{}]);
  if (scenario !== "preview") assert.ok(!document.querySelector('label:has(input[type=checkbox])'));
  assert.deepEqual(errors, []);
  dom.window.close();
  process.exit(0);
}
await until(() => !initialHead.isConnected);
assert.equal(document.title, initialTitle);
assert.equal(document.querySelector("main"), main, "React replaced the prerendered tree");
const button = document.querySelector(".theme-button");
await until(() => document.documentElement.dataset.theme === "light");
button.click();
await until(() => document.documentElement.dataset.theme === "dark");
if (path === "/en/") {
  const select = document.querySelector(".language-picker select");
  select.value = "fr-FR";
  select.dispatchEvent(new window.Event("change", { bubbles: true }));
  await until(() => location.pathname === "/fr/" && document.documentElement.lang === "fr-FR");
  assert.equal(document.querySelector("main"), main);
  assert.ok(document.querySelector('nav a[href="/fr/games"]'));
}
assert.deepEqual(errors, []);
dom.window.close();
process.exit(0);
