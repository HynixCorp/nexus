import assert from "node:assert/strict";
import { test } from "node:test";
import { create } from "@bufbuild/protobuf";
import { timestampFromDate } from "@bufbuild/protobuf/wkt";
import { PunishmentKind, PunishmentSchema, ReportSchema, ReportState } from "./gen/nexus/v1/moderation_pb.ts";
import { canNote, canResolve, canViewStaff, claimRequest, evidenceUrl, extendRequest, issueRequest,
  mayUseIP, noteRequest, punishmentActions, rankedRequest, resolveRequest, revokeRequest } from "./staff-model.ts";

test("staff page gates follow the network ladder", () => {
  for (const [roles, pages] of [
    [[], []],
    [["host", "media"], []],
    [["helper"], ["players", "reports"]],
    [["moderator"], ["players", "reports", "audit"]],
    [["senior_moderator"], ["players", "reports", "audit"]],
    [["admin"], ["players", "reports", "audit", "ranked", "servers"]],
    [["owner"], ["players", "reports", "audit", "ranked", "servers"]],
  ] as const) {
    const visible = ["players", "reports", "audit", "ranked", "servers", "unknown", "toString"].filter((view) => canViewStaff(roles, view));
    assert.deepEqual(visible, pages);
  }
});

test("report actions use the claim owner, and requests never supply an actor", () => {
  const report = create(ReportSchema, { id: "report", state: ReportState.CLAIMED, claimedBy: "viewer" });
  assert.ok(canNote(report, 10, "viewer"));
  assert.ok(!canNote(report, 20, "other"));
  assert.ok(!canResolve(report, 10, "viewer"));
  assert.ok(canResolve(report, 20, "viewer"));
  assert.ok(!canResolve(report, 30, "other"));
  assert.ok(canResolve(report, 40, "other"));
  report.state = ReportState.RESOLVED;
  assert.ok(!canNote(report, 40, "viewer"));
  assert.deepEqual(claimRequest(report.id), { reportId: "report" });
  assert.deepEqual(noteRequest(report.id, " checked "), { reportId: "report", message: "checked" });
  assert.deepEqual(resolveRequest(report.id, " closed "), { reportId: "report", resolution: "closed" });
  assert.throws(() => noteRequest(report.id, "🚩".repeat(257)), /1024 bytes/);
});

test("issue requests enforce helper bounds and restrict IP digests to senior moderators' bans", () => {
  const fields = new FormData();
  fields.set("reason", " Chat abuse ");
  fields.set("serverId", " lobby-3 ");
  fields.set("duration", "3600");
  fields.set("ipHash", "a".repeat(64));
  fields.set("evidence", " https://example.test/review ");
  assert.deepEqual(issueRequest("player", 10, 3600, PunishmentKind.TEMPMUTE, fields), {
    playerUuid: "player", kind: PunishmentKind.TEMPMUTE, duration: { seconds: 3600n },
    serverId: "lobby-3", reason: "Chat abuse", evidence: "https://example.test/review", ipHash: "",
  });
  assert.throws(() => issueRequest("player", 10, 3599, PunishmentKind.TEMPMUTE, fields), /3599/);
  assert.throws(() => issueRequest("player", 10, 3600, PunishmentKind.BAN, fields), /staff rank/);
  assert.equal(issueRequest("player", 20, 0, PunishmentKind.BAN, fields).ipHash, "");
  assert.ok(!mayUseIP(40, PunishmentKind.MUTE));
  const ban = issueRequest("player", 30, 0, PunishmentKind.BAN, fields);
  assert.equal(ban.ipHash, "a".repeat(64));
  assert.equal(ban.duration, undefined);
});

test("extension uses absolute expiry and revoke uses the specific punishment ID", () => {
  const expiresAt = timestampFromDate(new Date("2026-12-02T19:00:00Z"));
  const p = create(PunishmentSchema, { id: "punishment", expiresAt, issuerRank: 30, kind: PunishmentKind.TEMPBAN, matchesIp: true });
  const now = new Date("2026-12-02T18:00:00Z").getTime();
  assert.deepEqual(punishmentActions(p, 20, 0, now), { revoke: false, extend: false });
  assert.deepEqual(punishmentActions(p, 30, 0, now), { revoke: true, extend: true });
  assert.deepEqual(punishmentActions(p, 30, 30, now), { revoke: true, extend: false });
  assert.deepEqual(punishmentActions(p, 40, 0, now + 4_000_000), { revoke: false, extend: false });
  assert.deepEqual(revokeRequest(p.id, " Reviewed "), { punishmentId: p.id, reason: "Reviewed" });
  assert.deepEqual(extendRequest(p, "120", " Reviewed "), {
    punishmentId: p.id, expiresAt: timestampFromDate(new Date("2026-12-02T19:02:00Z")), reason: "Reviewed",
  });
});

test("ranked decisions name the server and match, and evidence only opens safe URLs", () => {
  const hold = { serverId: "duels-ranked-7", resultId: "ranked-4821" };
  for (const decision of ["clear", "confirm"] as const) {
    assert.deepEqual(rankedRequest(hold, decision, " Checked evidence "), {
      serverId: "duels-ranked-7", resultId: "ranked-4821", decision, reason: "Checked evidence",
    });
  }
  assert.throws(() => rankedRequest(hold, "confirm", "  "), /512 bytes/);
  assert.equal(evidenceUrl("https://example.test/review"), "https://example.test/review");
  for (const value of ["javascript:alert(1)", "data:text/plain,hi", "https://user:pass@example.test", "match evidence 12"]) {
    assert.equal(evidenceUrl(value), undefined);
  }
});
