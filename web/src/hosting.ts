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

/** Network roles, highest rank first. */
export const networkRoles = ["admin", "moderator", "host"] as const;

/** Roles a dashboard administrator may grant. Only an operator credential changes `admin`. */
export const grantableRoles = networkRoles.filter((role) => role !== "admin");

export const roleNames: Record<string, string> = { admin: "Admin", moderator: "Moderator", host: "Host" };

export function isAdmin(roles: readonly string[] | undefined) {
  return roles?.includes("admin") ?? false;
}

/** Known roles in rank order, without duplicates. */
export function orderRoles(roles: readonly string[]) {
  return networkRoles.filter((role) => roles.includes(role));
}

/** Whether a dashboard administrator may change this staff member's roles. */
export function editableByAdmin(roles: readonly string[]) {
  return !isAdmin(roles);
}
