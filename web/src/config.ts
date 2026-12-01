export const mockMode = import.meta.env.DEV && import.meta.env.VITE_NEXUS_MOCK !== "false";
export const playDomain = import.meta.env.VITE_NEXUS_PLAY_DOMAIN || (mockMode ? "play.nexus.example" : "play.localhost");
