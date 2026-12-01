import assert from "node:assert/strict";
import { test } from "node:test";
import {
  claimState, domainLeaseHours, editableByAdmin, grantableRoles, isAdmin, isOverQuota, leaseRemaining, newClaim,
  normalizeHostname, orderRoles, parseClaims, refusedByPlan, visibleTags, withClaim,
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

test("a claim holds its hostname for the lease and is verified once routed", () => {
  const claim = newClaim("mc.example.org", "token", "castle.play.example.test", now);
  assert.equal(claim.leaseUntil, now + domainLeaseHours * hour);
  assert.equal(claimState(claim, ["castle.play.example.test"], now), "pending");
  assert.equal(claimState(claim, ["castle.play.example.test"], claim.leaseUntil - 1), "pending");
  assert.equal(claimState(claim, ["castle.play.example.test"], claim.leaseUntil), "expired");
  assert.equal(claimState(claim, ["castle.play.example.test", "MC.example.org"], claim.leaseUntil + hour), "verified");
});

test("the remaining lease reads in whole hours, then minutes", () => {
  const claim = newClaim("mc.example.org", "token", "target", now);
  assert.equal(leaseRemaining(claim, now), "72 hours");
  assert.equal(leaseRemaining(claim, now + 70.5 * hour), "1 hour");
  assert.equal(leaseRemaining(claim, claim.leaseUntil - 45 * 60_000), "45 minutes");
  assert.equal(leaseRemaining(claim, claim.leaseUntil - 60_000), "1 minute");
  assert.equal(leaseRemaining(claim, claim.leaseUntil - 1), "less than a minute");
});

test("renewing a claim replaces the earlier entry for the same hostname", () => {
  const first = newClaim("mc.example.org", "token", "target", now);
  const other = newClaim("play.example.org", "other", "target", now);
  const renewed = newClaim("mc.example.org", "token", "target", now + hour);
  assert.deepEqual(withClaim([first, other], renewed), [renewed, other]);
});

test("stored claims survive only when complete", () => {
  const claim = newClaim("mc.example.org", "token", "target", now);
  assert.deepEqual(parseClaims(JSON.stringify([claim, { hostname: "x" }, null, "text"])), [claim]);
  assert.deepEqual(parseClaims("{"), []);
  assert.deepEqual(parseClaims(JSON.stringify({ hostname: "x" })), []);
  assert.deepEqual(parseClaims(null), []);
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
