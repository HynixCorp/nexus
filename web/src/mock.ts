import { create, fromJson, toJson, type JsonValue } from "@bufbuild/protobuf";
import { timestampFromDate } from "@bufbuild/protobuf/wkt";
import { Code, ConnectError, createRouterTransport } from "@connectrpc/connect";
import { playDomain } from "./config";
import { AuthService, BillingService, type WebSession } from "./gen/nexus/v1/auth_pb";
import { ServerKind, ServerPhase, Visibility } from "./gen/nexus/v1/common_pb";
import { MatchmakingService } from "./gen/nexus/v1/matchmaking_pb";
import { PlayerService } from "./gen/nexus/v1/player_pb";
import { ServerSchema, ServerService, type Server } from "./gen/nexus/v1/server_pb";
import { TemplateService } from "./gen/nexus/v1/template_pb";

const player = { uuid: "b9da4a27-e79e-45ef-a94c-7024e06503e9", name: "CedarFox" };
const other = "09313922-968e-4c0e-bf06-ea66502de851";
const quotas: Record<string, number> = { free: 1, plus: 3, pro: 10 };
const playerSessionKey = "nexus:demo-session";
const inMemory = new Map<string, string>();

function read(key: string): string | null {
  try { return localStorage.getItem(key); } catch { return inMemory.get(key) ?? null; }
}

function write(key: string, data: string) {
  try { localStorage.setItem(key, data); } catch { inMemory.set(key, data); }
}

const worlds = [
  { id: "srv-cedar", displayName: "Cedar Valley", slug: "cedar-valley", description: "A quiet survival world for friends.", ownerUuid: player.uuid, phase: ServerPhase.READY, onlinePlayers: 5 },
  { id: "srv-frost", displayName: "Frosthaven", slug: "frosthaven", description: "Snowy peaks and a town at the foot of the mountain.", ownerUuid: player.uuid, phase: ServerPhase.HIBERNATED, onlinePlayers: 0, visibility: Visibility.PRIVATE },
  { id: "srv-moss", displayName: "Mossy Hollow", slug: "mossy-hollow", description: "A community survival world with a market in the woods.", ownerUuid: other, phase: ServerPhase.READY, onlinePlayers: 23 },
  { id: "srv-sky", displayName: "Islands at Dusk", slug: "islands-at-dusk", description: "A fast SkyWars rotation over floating islands.", ownerUuid: other, phase: ServerPhase.READY, onlinePlayers: 16, gameType: "skywars", kind: ServerKind.CUSTOM_GAME },
  { id: "srv-uhc", displayName: "Afterlight UHC", slug: "afterlight-uhc", description: "Custom scenarios and weekend UHC matches.", ownerUuid: other, phase: ServerPhase.STARTING, onlinePlayers: 0, gameType: "uhc", kind: ServerKind.CUSTOM_GAME },
].map((entry) => create(ServerSchema, {
  kind: ServerKind.PERSISTENT, gameType: "survival", visibility: Visibility.PUBLIC, ...entry,
  hostnames: [`${entry.slug}.${playDomain}`], maxPlayers: 32, region: "us-east",
}));

function readServers(): Server[] {
  try {
    const saved = read("nexus:demo-servers");
    if (saved) return (JSON.parse(saved) as JsonValue[]).map((entry) => fromJson(ServerSchema, entry));
  } catch { /* Start with the seed if data is missing or outdated. */ }
  return worlds;
}

let catalog = readServers();
let plan = read("nexus:demo-plan") || "plus";
const dns = new Map<string, string>();

function save() {
  write("nexus:demo-servers", JSON.stringify(catalog.map((server) => toJson(ServerSchema, server))));
}

function viewer() {
  const expires = Number(read(playerSessionKey));
  return expires > Date.now() ? { player, expiresAt: timestampFromDate(new Date(expires)) } : undefined;
}

function login() {
  const expiry = new Date(Date.now() + 30 * 60 * 1000);
  write(playerSessionKey, String(expiry.getTime()));
  return { player, expiresAt: timestampFromDate(expiry) } as WebSession;
}

function signedIn() {
  if (!viewer()) throw new ConnectError("Sign in to continue.", Code.Unauthenticated);
}

function owned(id: string) {
  signedIn();
  const server = catalog.find((item) => item.id === id && item.ownerUuid === player.uuid);
  if (!server) throw new ConnectError("Server unavailable.", Code.NotFound);
  return server;
}

function transition(server: Server, next: ServerPhase) {
  setTimeout(() => {
    const existing = catalog.find((item) => item.id === server.id);
    if (existing && existing.phase === server.phase) {
      existing.phase = next;
      save();
    }
  }, 4500);
}


for (const server of catalog) {
  switch (server.phase) {
    case ServerPhase.STARTING: transition({ ...server }, ServerPhase.READY); break;
    case ServerPhase.HIBERNATING: transition({ ...server }, ServerPhase.HIBERNATED); break;
    case ServerPhase.STOPPING: transition({ ...server }, ServerPhase.TERMINATED); break;
  }
}

const templates = [
  { id: "survival-vanilla", displayName: "Vanilla Survival", description: "A persistent world with classic Minecraft rules.", gameType: "survival", kind: ServerKind.PERSISTENT, defaultMaxPlayers: 24, playerCreatable: true, requiredPlan: "free",
    options: [
      { key: "difficulty", displayName: "Difficulty", type: "enum", choices: ["peaceful", "easy", "normal", "hard"], defaultValue: "normal" },
      { key: "pvp", displayName: "Player combat", type: "bool", defaultValue: "false" },
      { key: "world.seed", displayName: "World seed", type: "string", description: "Leave empty for a random seed." },
    ],
  },
  { id: "uhc-custom", displayName: "Custom UHC", description: "Pick the scenarios and team size for your match.", gameType: "uhc", kind: ServerKind.CUSTOM_GAME, defaultMaxPlayers: 32, playerCreatable: true, requiredPlan: "free",
    options: [
      { key: "teams.size", displayName: "Team size", type: "int", defaultValue: "2", min: 1, max: 8 },
      { key: "uhc.scenarios", displayName: "Scenarios", type: "multi_enum", choices: ["cutclean", "timber", "no-clean"], defaultValue: "cutclean" },
    ],
  },
  { id: "skywars-custom", displayName: "Custom SkyWars", description: "Fight to be the last one standing on floating islands.", gameType: "skywars", kind: ServerKind.CUSTOM_GAME, defaultMaxPlayers: 16, playerCreatable: true, requiredPlan: "free", options: [] },
];

export const mockTransport = createRouterTransport((router) => {
  router.service(AuthService, {
    getSession: () => ({ session: viewer(), microsoftEnabled: true }),
    beginMicrosoftLogin: () => ({ authorizationUrl: "/auth/microsoft/callback?state=demo&code=demo" }),
    completeMicrosoftLogin: ({ state, code }) => {
      if (state !== "demo" || code !== "demo") throw new ConnectError("The demo sign-in link is invalid.", Code.Unauthenticated);
      return { session: login() };
    },
    redeemLinkCode: ({ code }) => {
      if (code.trim().toUpperCase() !== "NEXUS7") throw new ConnectError("Try the demo link code NEXUS7.", Code.Unauthenticated);
      return { session: login() };
    },
    logout: () => { write(playerSessionKey, ""); return {}; },
    resolveMinecraftPlayer: ({ name }) => {
      signedIn();
      if (name.toLowerCase() === player.name.toLowerCase()) return { player };
      if (!/^[A-Za-z0-9_]{1,16}$/.test(name)) throw new ConnectError("Enter a valid Minecraft name.", Code.InvalidArgument);
      const suffix = Array.from(name.toLowerCase()).reduce((hash, char) => (Math.imul(31, hash) + char.charCodeAt(0)) >>> 0, 0);
      return { player: { name, uuid: `e93f2cbf-e17d-40d7-98d8-${suffix.toString(16).padStart(12, "0")}` } };
    },
  });
  router.service(ServerService, {
    listServers: (request) => {
      const { ownerUuid, kinds, gameTypes, search, page, orderBy } = request;
      if (ownerUuid) signedIn();
      const term = search.toLowerCase().trim();
      const filtered = catalog.filter((server) =>
        (ownerUuid ? server.ownerUuid === player.uuid : server.visibility === Visibility.PUBLIC) &&
        (!kinds.length || kinds.includes(server.kind)) && (!gameTypes.length || gameTypes.includes(server.gameType)) &&
        (!term || [server.displayName, server.slug, server.description].some((field) => field.toLowerCase().includes(term))));
      if (orderBy === "created_desc") filtered.reverse();
      else filtered.sort((a, b) => b.onlinePlayers - a.onlinePlayers);
      const start = Number(page?.pageToken || 0);
      const end = start + (page?.pageSize || 50);
      return { servers: filtered.slice(start, end), nextPageToken: end < filtered.length ? String(end) : "" };
    },
    createServer: ({ templateId, displayName, slug, visibility, settings, region, description }) => {
      signedIn();
      if (catalog.filter((item) => item.ownerUuid === player.uuid && item.phase !== ServerPhase.TERMINATED).length >= quotas[plan]) {
        throw new ConnectError("Your current plan has no available server slots.", Code.ResourceExhausted);
      }
      const template = templates.find((item) => item.id === templateId);
      if (!template) throw new ConnectError("Template unavailable.", Code.NotFound);
      const generated = displayName.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "").slice(0, 60).replace(/-$/, "");
      const hostname = slug || generated || "minecraft";
      if (catalog.some((item) => item.slug === hostname)) throw new ConnectError("That server slug is already in use.", Code.AlreadyExists);
      const server = create(ServerSchema, {
        id: "srv-" + crypto.randomUUID().slice(0, 8), templateId, displayName, description, slug: hostname,
        ownerUuid: player.uuid, gameType: template.gameType, kind: template.kind, visibility, settings,
        region: region || "us-east", maxPlayers: template.defaultMaxPlayers, phase: ServerPhase.STARTING,
        hostnames: [`${hostname}.${playDomain}`],
      });
      catalog.push(server);
      save();
      transition({ ...server }, ServerPhase.READY);
      return { server };
    },
    updateServer: (request) => {
      const server = owned(request.id);
      server.visibility = request.visibility ?? server.visibility;
      server.motd = request.motd ?? server.motd;
      server.memberUuids = [...new Set([...server.memberUuids, ...request.addMemberUuids])].filter((uuid) => !request.removeMemberUuids.includes(uuid));
      save();
      return { server };
    },
    startServer: ({ id }) => {
      const server = owned(id);
      if (server.phase === ServerPhase.TERMINATED) throw new ConnectError("A terminated server cannot be restarted.", Code.FailedPrecondition);
      server.phase = ServerPhase.STARTING;
      save();
      transition({ ...server }, ServerPhase.READY);
      return { server };
    },
    stopServer: ({ id }) => {
      const server = owned(id);
      const persistent = server.kind === ServerKind.PERSISTENT;
      server.phase = persistent ? ServerPhase.HIBERNATING : ServerPhase.STOPPING;
      server.onlinePlayers = 0;
      save();
      transition({ ...server }, persistent ? ServerPhase.HIBERNATED : ServerPhase.TERMINATED);
      return { server };
    },
    deleteServer: ({ id }) => {
      owned(id);
      catalog = catalog.filter((item) => item.id !== id);
      save();
      return {};
    },
    addCustomDomain: ({ id, hostname }) => {
      const server = owned(id);
      if (plan === "free") throw new ConnectError("This feature requires Plus or Pro.", Code.PermissionDenied);
      const token = dns.get(hostname) || `demo-${crypto.randomUUID().slice(0, 8)}`;
      dns.set(hostname, token);
      return { cnameTarget: server.hostnames[0], verificationToken: token };
    },
  });
  router.service(TemplateService, { listTemplates: () => { signedIn(); return { templates }; } });
  router.service(MatchmakingService, {
    getQueues: () => ({ queues: [
      { gameType: "uhc", mode: "solo", playersQueued: 14, playersInGame: 26 },
      { gameType: "skywars", mode: "duos", playersQueued: 9, playersInGame: 32 },
    ] }),
  });
  router.service(PlayerService, {
    getProfile: () => {
      signedIn();
      return { profile: { ...player, plan, maxOwnedServers: quotas[plan], ownedServers: catalog.filter((server) => server.ownerUuid === player.uuid && server.phase !== ServerPhase.TERMINATED).length } };
    },
    getStats: ({ gameType }) => {
      signedIn();
      const entries = gameType === "uhc" ? { wins: 14, kills: 86, deaths: 35, matches: 49 } : { wins: 3, kills: 18, deaths: 9, matches: 12 };
      return { stats: { uuid: player.uuid, gameType, stats: Object.entries(entries).map(([key, value]) => ({ key, value: BigInt(value) })) } };
    },
    leaderboard: ({ gameType, statKey, limit }) => {
      const names = ["QuartzOwl", "MossyPixel", "CedarFox", "RedstoneEra", "BirchRiver"];
      const scores = statKey === "wins" ? [39, 26, 14, 12, 8] : [180, 120, 86, 40, 16];
      return { entries: names.slice(0, limit).map((name, index) => ({ player: { name }, rank: index + 1, value: BigInt(scores[index] / (gameType === "uhc" ? 1 : 2) | 0) })) };
    },
  });
  router.service(BillingService, {
    getBillingStatus: () => ({ enabled: true }),
    createCheckout: (request) => {
      signedIn();
      if (request.plan === "manage") return { checkoutUrl: "/plans" };
      if (request.plan !== "plus" && request.plan !== "pro") throw new ConnectError("Choose a paid plan.", Code.InvalidArgument);
      plan = request.plan;
      write("nexus:demo-plan", plan);
      return { checkoutUrl: "/plans?checkout=complete" };
    },
  });
});
