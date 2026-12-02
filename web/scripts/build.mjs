import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { build } from "vite";

const outDir = resolve(process.argv[2] || "dist");
process.env.NEXUS_WEB_BUILD_TIME = new Date().toISOString();
await build({ build: { outDir, emptyOutDir: outDir === resolve("dist") } });
let shell = await readFile(join(outDir, "index.html"), "utf8");
// Inline tiny blocking stylesheets (e.g. navigation controls). Larger styles
// stay content-hashed so they can be reused across all locale and product pages.
for (const [tag, asset] of shell.matchAll(/<link rel="stylesheet"[^>]+href="(\/assets\/[^"]+\.css)"[^>]*>/g)) {
  const css = await readFile(join(outDir, asset), "utf8");
  if (css.length <= 1024 && !css.includes("url(")) shell = shell.replace(tag, () => `<style>${css}</style>`);
}
// Keep the short-lived server build under node_modules for normal package resolution.
const temp = await mkdtemp(resolve("node_modules/.prerender-"));
try {
  await build({ build: { ssr: "src/prerender.tsx", outDir: temp, copyPublicDir: false } });
  const { staticFiles } = await import(pathToFileURL(join(temp, "prerender.js")));
  let count = 0;
  for (const [file, contents] of staticFiles(shell)) {
    const path = join(outDir, file);
    await mkdir(dirname(path), { recursive: true });
    await writeFile(path, contents);
    count++;
  }
  console.log(`Generated ${count} static files`);
} finally {
  await rm(temp, { recursive: true, force: true });
}
