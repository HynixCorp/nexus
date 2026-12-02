import { existsSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { fromJson, type JsonValue } from "@bufbuild/protobuf";
import { defineConfig, loadEnv, type Connect } from "vite";
import { parse } from "yaml";
import { negotiateLanguage } from "./src/locale-selection";
import { EconomyProductSchema } from "./src/gen/nexus/v1/economy_pb";
import { availability } from "./src/store-model";
import react from "@vitejs/plugin-react";
import tailwind from "@tailwindcss/vite";

const languageHeader: Connect.NextHandleFunction = (req, res, next) => {
  if (req.headers.accept?.includes("text/html")) {
    const locale = negotiateLanguage(req.headers["accept-language"] ?? "");
    res.setHeader("Set-Cookie", `nexus_browser_locale=${locale}; Path=/; SameSite=Lax`);
    res.setHeader("Vary", "Accept-Language");
  }
  next();
};

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), ["NEXUS_", "VITE_NEXUS_"]);
  const configPath = resolve(env.NEXUS_WEB_ECONOMY_CONFIG || "../services/internal/economy/default.yaml");
  const { products } = parse(readFileSync(configPath, "utf8"));
  if (!Array.isArray(products)) throw new Error("Economy config must contain a products array");
  const catalogTime = new Date(env.NEXUS_WEB_BUILD_TIME || Date.now());
  const ids = new Set<string>();
  const publicProducts = products.filter((raw: JsonValue) => {
    const product = fromJson(EconomyProductSchema, raw);
    const { id } = product;
    if (!/^[a-zA-Z0-9_-]+$/.test(id) || ids.has(id)) throw new Error(`Invalid or duplicate product id: ${id}`);
    ids.add(id);
    return availability(product, catalogTime) === "available";
  });
  return {
    define: {
      __NEXUS_PUBLIC_PRODUCTS__: JSON.stringify(publicProducts),
      __NEXUS_CATALOG_TIME__: JSON.stringify(catalogTime.toISOString()),
    },
    plugins: [react(), tailwind(), {
      name: "nexus-language-header",
      configureServer(server) { server.middlewares.use(languageHeader); },
      configurePreviewServer(server) {
        server.middlewares.use(languageHeader);
        server.middlewares.use((req, _res, next) => {
          const path = (req.url || "/").split("?")[0].replace(/\/+$/, "");
          if (req.headers.accept?.includes("text/html") && /^\/[a-zA-Z0-9_/%-]*$/.test(path)) {
            const dir = resolve(server.config.root, server.config.build.outDir);
            const page = path + "/index.html";
            const family = path.match(/^(\/(?:en\/|es\/|pt-BR\/|fr\/|de\/)?(?:players|guilds|tournaments|store\/product))\/[^/]+$/);
            req.url = existsSync(join(dir, page)) ? page : family ? family[1] + "/detail.html" : "/spa.html";
          }
          next();
        });
      },
    }],
    server: {
      port: 5173,
      strictPort: true,
      proxy: {
        "^/nexus\\.v1\\.": { target: env.NEXUS_DEV_CONTROLPLANE_URL || "http://localhost:8080" },
      },
    },
  };
});
