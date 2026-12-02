import { create, type MessageInitShape } from "@bufbuild/protobuf";
import { timestampFromDate, timestampDate } from "@bufbuild/protobuf/wkt";
import { Code, ConnectError, type ConnectRouter, type ServiceImpl } from "@connectrpc/connect";
import { ServerPhase } from "./gen/nexus/v1/common_pb";
import { ModerationService, PunishmentKind, PunishmentSchema, ReportCategory, ReportSchema, ReportState } from "./gen/nexus/v1/moderation_pb";
import { ProgressionService, RankedReviewHoldSchema } from "./gen/nexus/v1/progression_pb";
import { StaffAuditSource, StaffService, type StaffAuditEntrySchema } from "./gen/nexus/v1/staff_pb";
import { rankOf, roleRanks } from "./hosting";
import { canNote, canResolve, maxPunishmentSeconds, mayUseIP, punishmentActions, punishmentKinds, temporary } from "./staff-model";

type Profile = { uuid: string; name: string; roles: string[]; lastSeen: number };

const target = "3a19092d-6f30-4cd1-a146-2f337fa70995";
const alternate = "f3ffd58c-3703-4c9d-9eb5-d96fff008b34";
const moderator = "0a9d7c64-2f7e-4a7c-8a55-64c3b1f0e8d2";
const server = "duels-ranked-7";
const stamp = (offset = 0) => timestampFromDate(new Date(Date.now() + offset));
const hour = 3_600_000;

export function mockStaff(viewer: string, viewerRoles: () => string[], signedIn: () => void, directory: Profile[]) {
  const profiles = [...directory, { uuid: target, name: "ValeRunner", roles: [], lastSeen: Date.now() - hour },
    { uuid: alternate, name: "ValeScout", roles: [], lastSeen: Date.now() - 45 * hour }];
  const reports = [
    create(ReportSchema, { id: "0fbb63d3-c908-4377-8d36-81517dde0c14", targetUuid: target, reporterUuid: alternate,
      category: ReportCategory.CHAT, state: ReportState.OPEN, serverId: "lobby-3", createdAt: stamp(-hour),
      message: "Repeated insults after the match.",
      chatContext: [{ playerUuid: target, playerName: "ValeRunner", message: "Leave the queue already.", at: stamp(-hour) }] }),
    create(ReportSchema, { id: "a4805433-1bae-42ed-a0d4-71bbea1853b4", targetUuid: target, category: ReportCategory.CHEATING,
      state: ReportState.CLAIMED, serverId: server, createdAt: stamp(-2 * hour), claimedBy: moderator, claimedAt: stamp(-hour),
      message: "[NexusGuard] [Minigame] reach 1.03 blocks above limit 0.75, VL 6, confidence .96, RTT 38 ms, tick 12290. Result ranked-4821.",
      notes: [{ actor: moderator, at: stamp(-hour), message: "Checking the recording around the flag." }] }),
  ];
  const punishments = [
    create(PunishmentSchema, { id: "a30ee39b-75ad-447b-81a4-0ac53db9d1d3", playerUuid: target, kind: PunishmentKind.TEMPMUTE,
      reason: "Repeated personal attacks", evidence: "https://example.com/reviews/chat-123",
      issuedAt: stamp(-hour), expiresAt: stamp(hour * 3), issuedBy: moderator, issuerRank: roleRanks.moderator }),
    create(PunishmentSchema, { id: "cab1de28-70ed-43f2-9cef-95d51079c737", playerUuid: target, kind: PunishmentKind.WARN,
      reason: "Harassment in lobby chat", serverId: "lobby-3", issuedAt: stamp(-48 * hour), issuedBy: moderator, issuerRank: roleRanks.moderator }),
  ];
  const holds = [
    create(RankedReviewHoldSchema, { serverId: server, resultId: "ranked-4821", flaggedPlayerUuid: target,
      game: "duels", mode: "ranked_solo", playedAt: stamp(-2 * hour) }),
    create(RankedReviewHoldSchema, { serverId: "bridge-2", resultId: "ranked-4814", flaggedPlayerUuid: alternate,
      game: "bridge", mode: "ranked_solo", playedAt: stamp(-6 * hour) }),
  ];
  type Entry = MessageInitShape<typeof StaffAuditEntrySchema>;
  const audit: Partial<Record<StaffAuditSource, Entry[]>> = {
    [StaffAuditSource.MODERATION]: [{ actor: moderator, principal: "moderator:proxy/edge-1",
      action: "IssuePunishment", target, result: "ok", at: stamp(-hour) }],
    [StaffAuditSource.ROLES]: [{ actor: `player:${viewer}`, action: "SetPlayerRoles", target: moderator,
      detail: "host → moderator, host · Trial completed", result: "ok", at: stamp(-24 * hour) }],
    [StaffAuditSource.TOURNAMENTS]: [{ actor: moderator, action: "resolve", target: "weekend-duels",
      detail: "Match 1-3 · Verified disconnect", result: "ok", at: stamp(-26 * hour) }],
    [StaffAuditSource.HOSTING_CONSOLE]: [{ actor: viewer, action: "weather", target: "srv-spruce",
      result: "sent", at: stamp(-hour) }],
  };
  function log(action: string, target: string, detail = "", source = StaffAuditSource.MODERATION) {
    (audit[source] ??= []).unshift({ actor: viewer, principal: `player:${viewer}`, action, target, detail, result: "ok", at: stamp() });
  }
  function requireRank(minimum: number) {
    signedIn();
    const rank = rankOf(viewerRoles());
    if (rank < minimum) throw new ConnectError("Your network role cannot perform this action.", Code.PermissionDenied);
    return rank;
  }
  function report(id: string) {
    const row = reports.find((item) => item.id === id);
    if (!row) throw new ConnectError("Report not found.", Code.NotFound);
    return row;
  }
  function punishment(id: string) {
    const row = punishments.find((item) => item.id === id);
    if (!row) throw new ConnectError("Punishment not found.", Code.NotFound);
    return row;
  }
  const ranked: Pick<ServiceImpl<typeof ProgressionService>, "listRankedReviews" | "reviewRankedResult"> = {
    listRankedReviews: ({ playerUuid }) => {
      requireRank(playerUuid ? roleRanks.moderator : roleRanks.admin);
      return { holds: holds.filter((item) => !playerUuid || item.flaggedPlayerUuid === playerUuid) };
    },
    reviewRankedResult: ({ serverId, resultId, decision, reason }) => {
      requireRank(roleRanks.admin);
      const index = holds.findIndex((item) => item.serverId === serverId && item.resultId === resultId);
      if (index < 0) throw new ConnectError("Ranked hold not found.", Code.NotFound);
      holds.splice(index, 1);
      log(decision, resultId, reason, StaffAuditSource.RANKED_REVIEWS);
      return { decision };
    },
  };
  return { ranked, mount(router: ConnectRouter) {
    router.service(StaffService, {
      lookupStaffPlayer: ({ query }) => {
        const rank = requireRank(roleRanks.helper);
        const found = profiles.find((entry) => entry.uuid === query || entry.name.toLowerCase() === query.toLowerCase());
        if (!found && !/^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i.test(query)) throw new ConnectError("No player with this name has joined Nexus.", Code.NotFound);
        return { profile: { uuid: query, roles: [], ...found, lastSeen: found ? timestampFromDate(new Date(found.lastSeen)) : undefined },
          helperMuteMaxSeconds: 86400n, presenceAvailable: rank >= roleRanks.moderator,
          currentServerId: rank >= roleRanks.moderator && found?.uuid === target ? server : "" };
      },
      listStaffAudit: ({ source, actor, action, target }) => {
        requireRank(source === StaffAuditSource.HOSTING_CONSOLE || source === StaffAuditSource.RANKED_REVIEWS ? roleRanks.admin : roleRanks.moderator);
        return { entries: (audit[source] ?? []).filter((a) => (!actor || a.actor === actor || a.principal === actor)
          && (!action || a.action === action) && (!target || a.target === target)) };
      },
      getStaffOverview: () => {
        requireRank(roleRanks.admin);
        return { liveCountsAvailable: true, reportingServers: 12, onlinePlayers: 84,
          fleets: [{ id: "lobby", template: "lobby", ready: 3, replicas: 3, joinable: 2, players: 23 },
            { id: "duels-ranked", template: "duels", ready: 4, replicas: 5, joinable: 1, inGame: 3, players: 18 }],
          officialRealms: [{ id: "srv-atlas", realm: "atlas", name: "Atlas Survival", phase: ServerPhase.READY, players: 29 }] };
      },
    });
    router.service(ModerationService, {
      listReports: ({ targetUuid, state, serverId, guardOnly }) => {
        requireRank(roleRanks.helper);
        return { reports: reports.filter((r) => (!targetUuid || r.targetUuid === targetUuid) && (!state || r.state === state)
          && (!serverId || r.serverId === serverId) && (!guardOnly || r.message.startsWith("[NexusGuard]"))) };
      },
      claimReport: ({ reportId }) => {
        requireRank(roleRanks.helper);
        const r = report(reportId);
        if (r.state !== ReportState.OPEN) throw new ConnectError("Report has already been claimed.", Code.FailedPrecondition);
        r.state = ReportState.CLAIMED;
        r.claimedBy = viewer;
        r.claimedAt = stamp();
        log("ClaimReport", reportId);
        return { report: r };
      },
      addReportNote: ({ reportId, message }) => {
        const rank = requireRank(roleRanks.helper);
        const r = report(reportId);
        if (!canNote(r, rank, viewer)) throw new ConnectError("This report is unavailable for notes.", Code.FailedPrecondition);
        r.notes.push({ $typeName: "nexus.v1.ReportNote", actor: viewer, message, at: stamp() });
        log("AddReportNote", reportId);
        return { report: r };
      },
      resolveReport: ({ reportId, resolution }) => {
        const rank = requireRank(roleRanks.moderator);
        const r = report(reportId);
        if (!canResolve(r, rank, viewer)) throw new ConnectError("This report is unavailable for resolution.", Code.FailedPrecondition);
        r.state = ReportState.RESOLVED;
        r.resolvedBy = viewer;
        r.resolvedAt = stamp();
        r.resolution = resolution;
        log("ResolveReport", reportId);
        return { report: r };
      },
      issuePunishment: ({ playerUuid, kind, reason, evidence, duration, serverId, ipHash }) => {
        const rank = requireRank(roleRanks.helper);
        const seconds = Number(duration?.seconds ?? 0);
        const limit = rank === roleRanks.helper ? 86400 : maxPunishmentSeconds;
        if (rank <= rankOf(profiles.find((p) => p.uuid === playerUuid)?.roles) || !punishmentKinds(rank).includes(kind)
            || ipHash && !mayUseIP(rank, kind) || temporary(kind) && (seconds < 1 || seconds > limit)) {
          throw new ConnectError("Your staff rank cannot issue this punishment.", Code.PermissionDenied);
        }
        const p = create(PunishmentSchema, { id: crypto.randomUUID(), playerUuid, kind, reason, evidence, serverId,
          issuedBy: viewer, issuedAt: stamp(), expiresAt: temporary(kind) ? stamp(seconds * 1000) : undefined,
          matchesIp: !!ipHash, issuerRank: rank });
        punishments.unshift(p);
        log("IssuePunishment", playerUuid);
        return { punishment: p };
      },
      revokePunishment: ({ punishmentId, reason }) => {
        const rank = requireRank(roleRanks.moderator);
        const p = punishment(punishmentId);
        if (!punishmentActions(p, rank, 0).revoke) throw new ConnectError("This punishment cannot be revoked.", Code.FailedPrecondition);
        p.revokedBy = viewer;
        p.revokedAt = stamp();
        p.revokeReason = reason;
        log("RevokePunishment", punishmentId);
        return { punishments: [p] };
      },
      extendPunishment: ({ punishmentId, reason, expiresAt }) => {
        const rank = requireRank(roleRanks.moderator);
        const p = punishment(punishmentId);
        const targetRank = rankOf(profiles.find((profile) => profile.uuid === p.playerUuid)?.roles);
        if (!punishmentActions(p, rank, targetRank).extend || !expiresAt || !p.expiresAt || timestampDate(expiresAt) < timestampDate(p.expiresAt)) {
          throw new ConnectError("This punishment cannot be extended.", Code.FailedPrecondition);
        }
        p.expiresAt = expiresAt;
        p.issuerRank = Math.max(p.issuerRank, rank);
        log("ExtendPunishment", punishmentId, reason);
        return { punishment: p };
      },
      history: ({ playerUuid }) => {
        requireRank(roleRanks.moderator);
        return { punishments: punishments.filter((p) => p.playerUuid === playerUuid) };
      },
      findAlts: ({ playerUuid }) => {
        requireRank(roleRanks.moderator);
        return { playerUuids: playerUuid === target ? [alternate] : playerUuid === alternate ? [target] : [] };
      },
    });
  } };
}
