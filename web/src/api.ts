import { createClient, type Transport } from "@connectrpc/connect";
import { createConnectTransport } from "@connectrpc/connect-web";
import { AuthService, BillingService } from "./gen/nexus/v1/auth_pb";
import { EconomyService } from "./gen/nexus/v1/economy_pb";
import { GrowthService } from "./gen/nexus/v1/growth_pb";
import { HostingService } from "./gen/nexus/v1/hosting_pb";
import { ModerationService } from "./gen/nexus/v1/moderation_pb";
import { StaffService } from "./gen/nexus/v1/staff_pb";
import { MatchmakingService } from "./gen/nexus/v1/matchmaking_pb";
import { PlayerService } from "./gen/nexus/v1/player_pb";
import { ProgressionService } from "./gen/nexus/v1/progression_pb";
import { ServerService, type ListServersRequest } from "./gen/nexus/v1/server_pb";
import { PreferencesService } from "./gen/nexus/v1/preferences_pb";
import { SocialService } from "./gen/nexus/v1/social_pb";
import { TournamentService } from "./gen/nexus/v1/tournaments_pb";
import { TemplateService } from "./gen/nexus/v1/template_pb";
import { mockMode } from "./config";

export { mockMode, playDomain } from "./config";
const mock = mockMode ? await import("./mock") : undefined;
export const finishDemoCheckout = mock?.finishMockCheckout;
const transport: Transport = mock?.mockTransport ?? createConnectTransport({
  baseUrl: import.meta.env.SSR ? "http://localhost" : window.location.origin,
  fetch: (input, init) => window.fetch(input, { ...init, credentials: "same-origin" }),
});

export const auth = createClient(AuthService, transport);
export const billing = createClient(BillingService, transport);
export const growth = createClient(GrowthService, transport);
export const hosting = createClient(HostingService, transport);
export const economy = createClient(EconomyService, transport);
export const progression = createClient(ProgressionService, transport);
export const social = createClient(SocialService, transport);
export const staff = createClient(StaffService, transport);
export const moderation = createClient(ModerationService, transport);
export const matchmaking = createClient(MatchmakingService, transport);
export const preferences = createClient(PreferencesService, transport);
export const players = createClient(PlayerService, transport);
export const servers = createClient(ServerService, transport);
export const tournaments = createClient(TournamentService, transport);
export const templates = createClient(TemplateService, transport);

export async function listAll(filters: Omit<Partial<ListServersRequest>, "page" | "$typeName" | "$unknown">, signal?: AbortSignal) {
  const results = [];
  let pageToken = "";
  do {
    const page = await servers.listServers({ ...filters, page: { pageSize: 200, pageToken } }, { signal });
    results.push(...page.servers);
    if (pageToken && page.nextPageToken === pageToken) throw new Error("The server directory returned an invalid page.");
    pageToken = page.nextPageToken;
  } while (pageToken);
  return results;
}

export function publicServers(filters: Pick<Partial<ListServersRequest>, "kinds" | "gameTypes" | "search">, signal?: AbortSignal) {
  return listAll({ publicOnly: true, ...filters }, signal);
}
