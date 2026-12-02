// Exercise the production bundle in an isolated browser DOM. Keep RPCs pending
// so a response cannot hide a hydration mismatch by replacing the first screen.
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { JSDOM } from "jsdom";

const [dir, file, path] = process.argv.slice(2);
const dom = new JSDOM(await readFile(join(dir, file), "utf8"), { url: "https://nexus.example" + path, pretendToBeVisual: true });
const { window } = dom;
for (const key of ["window", "document", "history", "location", "navigator", "MutationObserver", "localStorage", "sessionStorage", "PopStateEvent"]) {
  Object.defineProperty(globalThis, key, { configurable: true, value: window[key] });
}
window.matchMedia = () => ({ matches: true });
globalThis.fetch = window.fetch = () => new Promise(() => {});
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
  assert.ok(predicate(), errors.join("\n") || "Hydration effect did not run");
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
