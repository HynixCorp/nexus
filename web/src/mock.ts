import { create, fromJson, toJson, type JsonValue } from "@bufbuild/protobuf";
import { timestampFromDate } from "@bufbuild/protobuf/wkt";
import { Code, ConnectError, createRouterTransport } from "@connectrpc/connect";
import { mockStaff } from "./mock-staff";
import { mountMockTournaments } from "./mock-tournaments";
import { demoPlayers, mountMockCommunity } from "./mock-community";
import { createMockStore, demoPlayer as player } from "./mock-store";
import { playDomain } from "./config";
import { AuthService, BillingService, type WebSession } from "./gen/nexus/v1/auth_pb";
import { ServerKind, ServerPhase, Visibility } from "./gen/nexus/v1/common_pb";
import { MatchmakingService } from "./gen/nexus/v1/matchmaking_pb";
import { PreferencesService } from "./gen/nexus/v1/preferences_pb";
import { PlayerService } from "./gen/nexus/v1/player_pb";
import { canAdministerRoles, grantableBy, networkRoles, orderRoles, overQuotaTag, rankOf } from "./hosting";
import { PendingDomainSchema, ServerSchema, ServerService, type Server } from "./gen/nexus/v1/server_pb";
import { TemplateService } from "./gen/nexus/v1/template_pb";

const other = "09313922-968e-4c0e-bf06-ea66502de851";
const quotas: Record<string, number> = { free: 1, plus: 3, pro: 10 };
const domainQuotas: Record<string, number> = { free: 0, plus: 3, pro: 10 };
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
  { id: "srv-reef", displayName: "Coral Reef", slug: "coral-reef", description: "An ocean base under construction.", ownerUuid: player.uuid, phase: ServerPhase.HIBERNATED, onlinePlayers: 0, visibility: Visibility.UNLISTED },
  // The demo plan (Plus) covers three servers, so the newest world starts out paused.
  { id: "srv-ember", displayName: "Ember Reach", slug: "ember-reach", description: "A nether hub from an earlier Pro subscription.", ownerUuid: player.uuid, phase: ServerPhase.HIBERNATED, onlinePlayers: 0, visibility: Visibility.PRIVATE },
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

function isCustom(server: Server, host: string) {
  return host !== `${server.slug}.${playDomain}`;
}

/** Reserved custom domains across the player's servers, routed or not, as the plan counts them. */
function customDomains() {
  return catalog.filter((server) => server.ownerUuid === player.uuid)
    .reduce((total, server) => total + server.hostnames.filter((host) => isCustom(server, host)).length + server.pendingDomains.length, 0);
}

// Mirrors the control plane's plan reconciliation: the oldest servers keep the plan's slots, the rest
// are hibernated and tagged over-quota. Verified domains beyond the plan stop routing and are listed as
// plan-paused pending domains. Nothing is deleted, and an upgrade or a freed slot clears the marks.
function reconcile() {
  let domainSlots = domainQuotas[plan] ?? 0;
  for (const server of catalog) {
    if (server.ownerUuid !== player.uuid) continue;
    const verified = [
      ...server.hostnames.filter((host) => isCustom(server, host)),
      ...server.pendingDomains.filter((domain) => domain.verified).map((domain) => domain.hostname),
    ];
    server.hostnames = server.hostnames.filter((host) => !isCustom(server, host));
    server.pendingDomains = server.pendingDomains.filter((domain) => !domain.verified);
    for (const host of verified) {
      if (domainSlots-- > 0) server.hostnames.push(host);
      else server.pendingDomains.push(create(PendingDomainSchema, {
        hostname: host, verificationToken: dns.get(host) ?? "", cnameTarget: `${server.slug}.${playDomain}`, verified: true, planBlocked: true,
      }));
    }
  }
  let slots = quotas[plan] ?? 1;
  for (const server of catalog) {
    if (server.ownerUuid !== player.uuid || server.phase === ServerPhase.TERMINATED) continue;
    const covered = slots-- > 0;
    server.tags = server.tags.filter((tag) => tag !== overQuotaTag);
    if (covered) continue;
    server.tags.push(overQuotaTag);
    server.phase = ServerPhase.HIBERNATED;
    server.onlinePlayers = 0;
  }
  save();
}
reconcile();

type DemoStaff = { uuid: string; name: string; roles: string[]; lastSeen: number; updatedAt?: number; updatedBy?: string };
const day = 86_400_000;
const seedStaff: DemoStaff[] = [
  { ...player, roles: ["admin"], lastSeen: Date.now(), updatedAt: Date.now() - 40 * day, updatedBy: "admin:ops" },
  { uuid: "9b1e7c2a-3d4f-4e5a-8b6c-7d8e9f0a1b2c", name: "AspenCrown", roles: ["owner"], lastSeen: Date.now() - 2 * day, updatedAt: Date.now() - 60 * day, updatedBy: "admin:ops" },
  { uuid: "5f0c1f0e-5a0b-4d39-9a53-1d0c7f3a2b10", name: "QuartzOwl", roles: ["senior_moderator", "builder"], lastSeen: Date.now() - day, updatedAt: Date.now() - 31 * day, updatedBy: "player:9b1e7c2a-3d4f-4e5a-8b6c-7d8e9f0a1b2c" },
  { uuid: "0a9d7c64-2f7e-4a7c-8a55-64c3b1f0e8d2", name: "MossyPixel", roles: ["moderator", "host"], lastSeen: Date.now() - 3 * 3_600_000, updatedAt: Date.now() - 6 * day, updatedBy: `player:${player.uuid}` },
  { uuid: "7e2d4c6b-8a1f-4b3e-9c5d-0f1e2d3c4b5a", name: "FernLantern", roles: ["helper"], lastSeen: Date.now() - 5 * 3_600_000, updatedAt: Date.now() - 2 * day, updatedBy: "player:5f0c1f0e-5a0b-4d39-9a53-1d0c7f3a2b10" },
  { uuid: "c2f4b6d8-7e1a-4c3b-9d5f-8a6b4c2e0f13", name: "BirchRiver", roles: ["host", "media"], lastSeen: Date.now() - 9 * day },
];

function readStaff(): DemoStaff[] {
  try {
    const saved = read("nexus:demo-staff");
    if (saved) return JSON.parse(saved) as DemoStaff[];
  } catch { /* Start with the seed if data is missing or outdated. */ }
  return seedStaff;
}

const roster = readStaff();
const resolvedNames = new Map<string, string>();
const stamp = (time?: number) => time === undefined ? undefined : timestampFromDate(new Date(time));
const viewerRoles = () => roster.find((member) => member.uuid === player.uuid)?.roles ?? [];

function administrator() {
  signedIn();
  if (!canAdministerRoles(viewerRoles())) throw new ConnectError("Role administration requires an operator credential or a role that grants roles.", Code.PermissionDenied);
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

const store = createMockStore({ signedIn, viewerRoles, read, write });
export const finishMockCheckout = store.finishCheckout;

export const mockTransport = createRouterTransport((router) => {
  store.mount(router);
  const staff = mockStaff(player.uuid, viewerRoles, signedIn, roster);
  staff.mount(router);
  mountMockCommunity(router, store, () => !!viewer(), staff.ranked);
  mountMockTournaments(router, () => viewer() ? player : undefined);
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
      const known = demoPlayers.find((player) => player.name.toLowerCase() === name.toLowerCase());
      if (known) return { player: known };
      if (!/^[A-Za-z0-9_]{1,16}$/.test(name)) throw new ConnectError("Enter a valid Minecraft name.", Code.InvalidArgument);
      const suffix = Array.from(name.toLowerCase()).reduce((hash, char) => (Math.imul(31, hash) + char.charCodeAt(0)) >>> 0, 0);
      const resolved = { name, uuid: `e93f2cbf-e17d-40d7-98d8-${suffix.toString(16).padStart(12, "0")}` };
      resolvedNames.set(resolved.uuid, name);
      return { player: resolved };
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
      reconcile();
      transition({ ...server }, ServerPhase.READY);
      return { server };
    },
    updateServer: (request) => {
      const server = owned(request.id);
      server.visibility = request.visibility ?? server.visibility;
      server.motd = request.motd ?? server.motd;
      server.memberUuids = [...new Set([...server.memberUuids, ...request.addMemberUuids])].filter((uuid) => !request.removeMemberUuids.includes(uuid));
      if (request.addAdminMemberUuids.some((uuid) => !server.memberUuids.includes(uuid))) {
        throw new ConnectError("An admin must be a current member.", Code.FailedPrecondition);
      }
      // Losing membership also loses the admin grant.
      server.adminMemberUuids = [...new Set([...server.adminMemberUuids, ...request.addAdminMemberUuids])]
        .filter((uuid) => server.memberUuids.includes(uuid) && !request.removeAdminMemberUuids.includes(uuid));
      save();
      return { server };
    },
    startServer: ({ id }) => {
      const server = owned(id);
      if (server.phase === ServerPhase.TERMINATED) throw new ConnectError("A terminated server cannot be restarted.", Code.FailedPrecondition);
      reconcile();
      if (server.tags.includes(overQuotaTag)) {
        throw new ConnectError("this server exceeds the owner's current plan; upgrade the plan or delete another server to use it", Code.FailedPrecondition);
      }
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
      reconcile();
      return {};
    },
    addCustomDomain: ({ id, hostname }) => {
      const server = owned(id);
      if (plan === "free") throw new ConnectError("This feature requires Plus or Pro.", Code.PermissionDenied);
      if (server.hostnames.includes(hostname) || server.pendingDomains.some((domain) => domain.hostname === hostname && domain.verified)) {
        return { cnameTarget: server.hostnames[0], verificationToken: dns.get(hostname) ?? "" };
      }
      let claim = server.pendingDomains.find((domain) => domain.hostname === hostname);
      if (!claim) {
        if (customDomains() >= (domainQuotas[plan] ?? 0)) throw new ConnectError("plan custom domain limit reached", Code.ResourceExhausted);
        claim = create(PendingDomainSchema, {
          hostname, verificationToken: `demo-${crypto.randomUUID().slice(0, 8)}`, cnameTarget: server.hostnames[0],
          // Names under taken.* are held by another server, so the claim is a challenge.
          challenge: hostname.startsWith("taken."),
        });
        server.pendingDomains.push(claim);
        dns.set(hostname, claim.verificationToken);
      }
      claim.leaseExpiresAt = timestampFromDate(new Date(Date.now() + 72 * 3_600_000));
      save();
      // The demo "finds" the DNS records after a short while. Names under pending.* stay unverified,
      // which shows the lease and the renewal.
      if (!hostname.startsWith("pending.")) {
        setTimeout(() => {
          const current = catalog.find((item) => item.id === id);
          if (!current || !current.pendingDomains.some((domain) => domain.hostname === hostname)) return;
          current.pendingDomains = current.pendingDomains.filter((domain) => domain.hostname !== hostname);
          current.hostnames.push(hostname);
          reconcile();
        }, 20_000);
      }
      return { cnameTarget: claim.cnameTarget, verificationToken: claim.verificationToken, challenge: claim.challenge, leaseExpiresAt: claim.leaseExpiresAt };
    },
  });
  router.service(PreferencesService, { listPreferenceNamespaces: () => { signedIn(); return { namespaces: [] }; } });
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
      return { profile: { ...player, plan, roles: orderRoles(viewerRoles()), maxOwnedServers: quotas[plan], ownedServers: catalog.filter((server) => server.ownerUuid === player.uuid && server.phase !== ServerPhase.TERMINATED).length } };
    },
    listStaff: ({ role }) => {
      administrator();
      if (role && !networkRoles.some((known) => known === role)) throw new ConnectError("Unknown role.", Code.InvalidArgument);
      const rank = (member: DemoStaff) => networkRoles.findIndex((known) => member.roles.includes(known));
      return { staff: roster.filter((member) => member.roles.length && (!role || member.roles.includes(role)))
        .sort((a, b) => rank(a) - rank(b) || a.name.localeCompare(b.name))
        .map((member) => ({ uuid: member.uuid, name: member.name, roles: orderRoles(member.roles),
          lastSeen: stamp(member.lastSeen), updatedAt: stamp(member.updatedAt), updatedBy: member.updatedBy ?? "" })) };
    },
    setPlayerRoles: ({ uuid, roles }) => {
      administrator();
      if (roles.some((role) => !networkRoles.some((known) => known === role))) throw new ConnectError(`Unknown role; valid roles are ${networkRoles.join(", ")}.`, Code.InvalidArgument);
      const current = roster.find((member) => member.uuid === uuid);
      // A dashboard session is never an operator credential: the grant matrix applies.
      const before = current?.roles ?? [];
      if (uuid === player.uuid) throw new ConnectError("You cannot change your own roles.", Code.PermissionDenied);
      if (rankOf(before) >= rankOf(viewerRoles())) throw new ConnectError("This player's staff rank equals or exceeds yours.", Code.PermissionDenied);
      const grantable = grantableBy(viewerRoles());
      const changed = [...roles.filter((role) => !before.includes(role)), ...before.filter((role) => !roles.includes(role))];
      const refused = changed.find((role) => !grantable.includes(role));
      if (refused) throw new ConnectError(`Your roles cannot grant or remove ${refused}.`, Code.PermissionDenied);
      const next = orderRoles(roles);
      const member = current ?? { uuid, name: resolvedNames.get(uuid) ?? "", roles: [], lastSeen: Date.now() };
      if (!current) roster.push(member);
      Object.assign(member, { roles: next, updatedAt: Date.now(), updatedBy: `player:${player.uuid}` });
      write("nexus:demo-staff", JSON.stringify(roster));
      return { profile: { uuid, name: member.name, plan: "free", roles: next } };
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
      reconcile();
      return { checkoutUrl: "/plans?checkout=complete" };
    },
  });
});
