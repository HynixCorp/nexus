import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  canAdministerRoles, claimState, domainLeaseHours, editableBy, grantableBy, isOverQuota, leaseRemaining, mergeRoleChoice,
  networkRoles, normalizeHostname, orderRoles, rankOf, refusedByPlan, roleGrants, roleNames, roleRanks, roleSummaries,
  timestampMillis, visibleTags, type PendingClaim,
} from "./hosting.ts";

const hour = 3_600_000;
const now = Date.UTC(2026, 11, 1, 12);

test("the over-quota tag marks a paused server and stays out of the tag list", () => {
  assert.equal(isOverQuota(["smp", "over-quota"]), true);
  assert.equal(isOverQuota(["smp"]), false);
  assert.deepEqual(visibleTags(["smp", "over-quota"]), ["smp"]);
});

test("a start refused for the plan is recognized from the message or the marker", () => {
  const owner = { code: 9, rawMessage: "this server exceeds the owner's current plan; upgrade the plan or delete another server to use it" };
  const guest = { code: 9, rawMessage: "server is unavailable to wake" };
  assert.equal(refusedByPlan(owner, []), true);
  assert.equal(refusedByPlan(guest, ["over-quota"]), true);
  assert.equal(refusedByPlan(guest, []), false);
  assert.equal(refusedByPlan({ code: 9, rawMessage: "a terminated server cannot be restarted" }, []), false);
  assert.equal(refusedByPlan({ code: 7, rawMessage: owner.rawMessage }, ["over-quota"]), false);
  assert.equal(refusedByPlan(new Error(owner.rawMessage), []), false);
  assert.equal(refusedByPlan(undefined, ["over-quota"]), false);
});

function pending(overrides: Partial<PendingClaim> = {}): PendingClaim {
  return {
    hostname: "mc.example.org", token: "token", target: "castle.play.example.test", leaseUntil: now + domainLeaseHours * hour,
    challenge: false, planBlocked: false, verified: false, ...overrides,
  };
}

test("a pending claim reports its state from the control plane", () => {
  const claim = pending();
  assert.equal(claimState(claim, now), "pending");
  assert.equal(claimState(claim, claim.leaseUntil - 1), "pending");
  assert.equal(claimState(claim, claim.leaseUntil), "expired");
  assert.equal(claimState(pending({ challenge: true }), now), "challenge");
  assert.equal(claimState(pending({ verified: true, planBlocked: true, leaseUntil: 0 }), now), "paused");
  // A claim recorded before leases existed has no lease and never reads as expired.
  assert.equal(claimState(pending({ leaseUntil: 0 }), now + 1000 * hour), "pending");
});

test("protobuf timestamps convert to milliseconds", () => {
  assert.equal(timestampMillis(undefined), 0);
  assert.equal(timestampMillis({ seconds: 1_764_590_400n, nanos: 250_000_000 }), 1_764_590_400_250);
});

test("the remaining lease reads in whole hours, then minutes", () => {
  const claim = pending();
  assert.equal(leaseRemaining(claim, now), "72 hours");
  assert.equal(leaseRemaining(claim, now + 70.5 * hour), "1 hour");
  assert.equal(leaseRemaining(claim, claim.leaseUntil - 45 * 60_000), "45 minutes");
  assert.equal(leaseRemaining(claim, claim.leaseUntil - 60_000), "1 minute");
  assert.equal(leaseRemaining(claim, claim.leaseUntil - 1), "less than a minute");
});

test("hostnames are compared in lower case without a trailing dot", () => {
  assert.equal(normalizeHostname("  MC.Example.ORG. "), "mc.example.org");
});

type CatalogRole = { id: string; name: string; rank?: number; grants?: string[] };

test("role IDs, names, ranks and grants match the canonical catalog", () => {
  const file = new URL("../../platform/client/src/main/resources/nexus/roles.json", import.meta.url);
  const catalog = JSON.parse(readFileSync(file, "utf8")) as { schema: number; roles: CatalogRole[] };
  assert.equal(catalog.schema, 1);
  assert.deepEqual([...networkRoles], catalog.roles.map((role) => role.id));
  for (const role of catalog.roles) {
    assert.equal(roleNames[role.id], role.name, `${role.id} name`);
    assert.equal(roleRanks[role.id] ?? 0, role.rank ?? 0, `${role.id} rank`);
    assert.deepEqual(orderRoles(roleGrants[role.id] ?? []), orderRoles(role.grants ?? []), `${role.id} grants`);
    assert.equal((roleGrants[role.id] ?? []).length, (role.grants ?? []).length, `${role.id} grant count`);
    assert.ok(roleSummaries[role.id], `${role.id} summary`);
  }
});

test("the grant matrix follows the staff ranks", () => {
  assert.deepEqual(grantableBy(["owner"]), ["admin", "senior_moderator", "moderator", "helper", "media", "host", "builder"]);
  assert.deepEqual(grantableBy(["admin", "host"]), ["senior_moderator", "moderator", "helper", "media", "host", "builder"]);
  assert.deepEqual(grantableBy(["senior_moderator"]), ["helper"]);
  assert.deepEqual(grantableBy(["moderator", "helper", "host"]), []);
  assert.equal(canAdministerRoles(["senior_moderator"]), true);
  assert.equal(canAdministerRoles(["moderator"]), false);
  assert.equal(canAdministerRoles(undefined), false);
  assert.equal(rankOf(["host", "helper"]), 10);
  assert.equal(rankOf([]), 0);
  assert.deepEqual(orderRoles(["host", "unknown", "admin", "host"]), ["admin", "host"]);
});

test("staff members are editable only below the viewer's rank", () => {
  const owner = { uuid: "o", roles: ["owner"] };
  const senior = { uuid: "s", roles: ["senior_moderator"] };
  assert.equal(editableBy(owner, { uuid: "a", roles: ["admin"] }), true);
  assert.equal(editableBy(owner, owner), false);
  assert.equal(editableBy(senior, { uuid: "h", roles: ["helper", "host"] }), true);
  assert.equal(editableBy(senior, { uuid: "m", roles: ["moderator"] }), true, "a senior moderator may add helper to a moderator");
  assert.equal(editableBy(senior, { uuid: "a", roles: ["admin"] }), false);
  assert.equal(editableBy(senior, { uuid: "p", roles: ["senior_moderator"] }), false);
  assert.equal(editableBy({ uuid: "m", roles: ["moderator"] }, { uuid: "x", roles: [] }), false);
});

test("saving keeps the roles the viewer cannot change", () => {
  assert.deepEqual(mergeRoleChoice(["helper", "host"], [], ["helper"]), ["host"]);
  assert.deepEqual(mergeRoleChoice(["host"], ["helper", "admin"], ["helper"]), ["helper", "host"]);
  assert.deepEqual(mergeRoleChoice(["moderator"], ["senior_moderator"], grantableBy(["admin"])), ["senior_moderator"]);
});
