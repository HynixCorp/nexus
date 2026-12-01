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

/** DNS records of a claim this browser requested, kept so the owner can find them again. */
export type DomainClaim = { hostname: string; token: string; target: string; leaseUntil: number };

export type ClaimState = "verified" | "pending" | "expired";

export function normalizeHostname(input: string) {
  return input.trim().toLowerCase().replace(/\.$/, "");
}

export function newClaim(hostname: string, token: string, target: string, now: number): DomainClaim {
  return { hostname, token, target, leaseUntil: now + domainLeaseHours * 3_600_000 };
}

/** A claim is verified once the server routes the hostname, and expires with its lease otherwise. */
export function claimState(claim: DomainClaim, routedHostnames: readonly string[], now: number): ClaimState {
  if (routedHostnames.some((host) => host.toLowerCase() === claim.hostname)) return "verified";
  return now < claim.leaseUntil ? "pending" : "expired";
}

/** Adds or replaces the claim for a hostname, newest first. */
export function withClaim(claims: readonly DomainClaim[], claim: DomainClaim): DomainClaim[] {
  return [claim, ...claims.filter((entry) => entry.hostname !== claim.hostname)];
}

/** "71 hours", "45 minutes" or "less than a minute" until the lease ends. */
export function leaseRemaining(claim: DomainClaim, now: number) {
  const minutes = Math.floor((claim.leaseUntil - now) / 60_000);
  if (minutes < 1) return "less than a minute";
  if (minutes < 60) return `${minutes} minute${minutes === 1 ? "" : "s"}`;
  const hours = Math.floor(minutes / 60);
  return `${hours} hour${hours === 1 ? "" : "s"}`;
}

/** Reads stored claims, dropping anything that is not a complete claim. */
export function parseClaims(stored: string | null): DomainClaim[] {
  if (!stored) return [];
  try {
    const parsed: unknown = JSON.parse(stored);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((entry): entry is DomainClaim =>
      typeof entry === "object" && entry !== null &&
      typeof (entry as DomainClaim).hostname === "string" && typeof (entry as DomainClaim).token === "string" &&
      typeof (entry as DomainClaim).target === "string" && Number.isFinite((entry as DomainClaim).leaseUntil));
  } catch {
    return [];
  }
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
