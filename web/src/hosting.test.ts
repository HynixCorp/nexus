import assert from "node:assert/strict";
import { test } from "node:test";
import {
  claimState, domainLeaseHours, editableByAdmin, grantableRoles, isAdmin, isOverQuota, leaseRemaining,
  normalizeHostname, orderRoles, refusedByPlan, timestampMillis, visibleTags, type PendingClaim,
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

test("dashboard administrators manage every role except admin", () => {
  assert.deepEqual(grantableRoles, ["moderator", "host"]);
  assert.deepEqual(orderRoles(["host", "unknown", "admin", "host"]), ["admin", "host"]);
  assert.equal(isAdmin(["moderator", "admin"]), true);
  assert.equal(isAdmin(undefined), false);
  assert.equal(editableByAdmin(["moderator", "host"]), true);
  assert.equal(editableByAdmin(["admin"]), false);
});
