import { createClient, type Transport } from "@connectrpc/connect";
import { createConnectTransport } from "@connectrpc/connect-web";
import { AuthService, BillingService } from "./gen/nexus/v1/auth_pb";
import { MatchmakingService } from "./gen/nexus/v1/matchmaking_pb";
import { PlayerService } from "./gen/nexus/v1/player_pb";
import { ServerService, type ListServersRequest } from "./gen/nexus/v1/server_pb";
import { TemplateService } from "./gen/nexus/v1/template_pb";
import { mockMode } from "./config";

export { mockMode, playDomain } from "./config";
const transport: Transport = mockMode
  ? (await import("./mock")).mockTransport
  : createConnectTransport({
      baseUrl: window.location.origin,
      fetch: (input, init) => window.fetch(input, { ...init, credentials: "same-origin" }),
    });

export const auth = createClient(AuthService, transport);
export const billing = createClient(BillingService, transport);
export const matchmaking = createClient(MatchmakingService, transport);
export const players = createClient(PlayerService, transport);
export const servers = createClient(ServerService, transport);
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
