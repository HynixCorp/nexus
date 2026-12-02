// Plan pauses, custom-domain claims and network roles as the control plane defines them.
// This module has no imports, so `node --test` can run its tests without a bundler.

/** Tag the control plane adds to `Server.tags` while the owner's plan does not cover a server. */
export const overQuotaTag = "over-quota";

export function isOverQuota(tags: readonly string[]) {
  return tags.includes(overQuotaTag);
}

/** Tags worth showing to players. The pause marker is rendered as a badge instead. */
export function visibleTags(tags: readonly string[]) {
  return tags.filter((tag) => tag !== overQuotaTag);
}

const failedPrecondition = 9;

/**
 * Whether StartServer was refused because of the owner's plan. The control plane says so in the
 * message for owners and members. The pause marker covers a listing that already shows it.
 */
export function refusedByPlan(error: unknown, tags: readonly string[]) {
  if (typeof error !== "object" || error === null) return false;
  const { code, rawMessage } = error as { code?: unknown; rawMessage?: unknown };
  if (code !== failedPrecondition) return false;
  return isOverQuota(tags) || (typeof rawMessage === "string" && rawMessage.includes("current plan"));
}

/** How long the control plane holds an unverified custom-domain claim. */
export const domainLeaseHours = 72;

/**
 * A reserved hostname that does not route yet, from `Server.pending_domains`. `leaseUntil` is in
 * milliseconds and 0 when no lease applies (verified domains and claims recorded before leases existed).
 */
export type PendingClaim = {
  hostname: string; token: string; target: string; leaseUntil: number;
  challenge: boolean; planBlocked: boolean; verified: boolean;
};

/**
 * `paused`: verified but beyond the plan's limit. `challenge`: another server holds the hostname.
 * `expired`: the lease ended and the control plane releases the claim on its next pass.
 */
export type ClaimState = "pending" | "challenge" | "paused" | "expired";

export function normalizeHostname(input: string) {
  return input.trim().toLowerCase().replace(/\.$/, "");
}

export function claimState(claim: PendingClaim, now: number): ClaimState {
  if (claim.verified || claim.planBlocked) return "paused";
  if (claim.leaseUntil > 0 && now >= claim.leaseUntil) return "expired";
  return claim.challenge ? "challenge" : "pending";
}

/** Milliseconds since the epoch for a protobuf timestamp, or 0 when it is unset. */
export function timestampMillis(timestamp: { seconds: bigint; nanos: number } | undefined) {
  return timestamp ? Number(timestamp.seconds) * 1000 + Math.floor(timestamp.nanos / 1_000_000) : 0;
}

/** "71 hours", "45 minutes" or "less than a minute" until the lease ends. */
export function leaseRemaining(claim: PendingClaim, now: number) {
  const minutes = Math.floor((claim.leaseUntil - now) / 60_000);
  if (minutes < 1) return "less than a minute";
  if (minutes < 60) return `${minutes} minute${minutes === 1 ? "" : "s"}`;
  const hours = Math.floor(minutes / 60);
  return `${hours} hour${hours === 1 ? "" : "s"}`;
}

/**
 * Network roles in display order, as the control plane and the canonical catalog
 * (platform/client/src/main/resources/nexus/roles.json) define them. A test fails when they drift.
 */
export const networkRoles = ["owner", "admin", "senior_moderator", "moderator", "helper", "media", "host", "builder"] as const;
export type NetworkRole = (typeof networkRoles)[number];

export const roleNames: Record<string, string> = {
  owner: "Owner", admin: "Admin", senior_moderator: "Senior Moderator", moderator: "Moderator", helper: "Helper",
  media: "Media", host: "Host", builder: "Builder",
};

/** One-line summary of each role for the grant form. */
export const roleSummaries: Record<string, string> = {
  owner: "Everything, including naming admins.",
  admin: "All moderation and server administration. Grants every role below admin.",
  senior_moderator: "Moderator powers plus IP-linked punishments. Grants helper.",
  moderator: "Bans, mutes of any length, history, alt lookups and report resolution.",
  helper: "Trial staff: warnings, kicks, short mutes, reports and staff chat.",
  media: "Display tag only.",
  host: "Hosts official and custom events.",
  builder: "Builds in the lobby.",
};

/** Staff ranks. Roles without a rank carry no moderation authority. */
export const roleRanks: Record<string, number> = { owner: 50, admin: 40, senior_moderator: 30, moderator: 20, helper: 10 };

/** The roles each role may grant or remove. Grants are not inherited. */
export const roleGrants: Record<string, readonly string[]> = {
  owner: ["admin", "senior_moderator", "moderator", "helper", "host", "builder", "media"],
  admin: ["senior_moderator", "moderator", "helper", "host", "builder", "media"],
  senior_moderator: ["helper"],
};

/** Known roles in display order, without duplicates. */
export function orderRoles(roles: readonly string[]): string[] {
  return networkRoles.filter((role) => roles.includes(role));
}

/** The highest staff rank among the roles, 0 without a staff role. */
export function rankOf(roles: readonly string[] | undefined) {
  return Math.max(0, ...(roles ?? []).map((role) => roleRanks[role] ?? 0));
}

/** The roles a player holding these roles may grant or remove, in display order. */
export function grantableBy(roles: readonly string[] | undefined): string[] {
  return orderRoles((roles ?? []).flatMap((role) => roleGrants[role] ?? []));
}

/** Whether a player with these roles may open the Staff page and manage roles. */
export function canAdministerRoles(roles: readonly string[] | undefined) {
  return grantableBy(roles).length > 0;
}

/**
 * Whether the viewer may change a member's roles: never their own, never someone at or above their staff rank,
 * and only with at least one role they can grant.
 */
export function editableBy(viewer: { uuid: string; roles: readonly string[] }, member: { uuid: string; roles: readonly string[] }) {
  return viewer.uuid !== member.uuid && canAdministerRoles(viewer.roles) && rankOf(member.roles) < rankOf(viewer.roles);
}

/**
 * The role set to save: the viewer's choices among the roles they can grant, plus the member's other roles,
 * which the viewer cannot change and the API would refuse to remove.
 */
export function mergeRoleChoice(current: readonly string[], chosen: readonly string[], grantable: readonly string[]) {
  return orderRoles([...current.filter((role) => !grantable.includes(role)), ...chosen.filter((role) => grantable.includes(role))]);
}
