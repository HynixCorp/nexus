import { defineConfig, loadEnv } from "vite";
import react from "@vitejs/plugin-react";
import tailwind from "@tailwindcss/vite";

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), "NEXUS_");
  return {
    plugins: [react(), tailwind()],
    server: {
      port: 5173,
      strictPort: true,
      proxy: {
        "^/nexus\\.v1\\.": { target: env.NEXUS_DEV_CONTROLPLANE_URL || "http://localhost:8080" },
      },
    },
  };
});
