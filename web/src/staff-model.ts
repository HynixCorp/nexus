import { timestampFromDate, timestampDate } from "@bufbuild/protobuf/wkt";
import { roleRanks, rankOf } from "./hosting.ts";
import { PunishmentKind, ReportState, type Punishment, type Report } from "./gen/nexus/v1/moderation_pb.ts";
import type { RankedReviewHold } from "./gen/nexus/v1/progression_pb.ts";

export const staffViews = {
  players: { title: "Player lookup", rank: roleRanks.helper },
  reports: { title: "Reports", rank: roleRanks.helper },
  ranked: { title: "Ranked review", rank: roleRanks.admin },
  audit: { title: "Audit log", rank: roleRanks.moderator },
  servers: { title: "Server overview", rank: roleRanks.admin },
};
export type StaffView = keyof typeof staffViews;

export function canViewStaff(roles: readonly string[] | undefined, view: string): view is StaffView {
  return Object.hasOwn(staffViews, view) && rankOf(roles) >= staffViews[view as StaffView].rank;
}

export const punishmentNames: Record<PunishmentKind, string> = {
  [PunishmentKind.UNSPECIFIED]: "Unknown punishment",
  [PunishmentKind.WARN]: "Warning",
  [PunishmentKind.KICK]: "Kick",
  [PunishmentKind.TEMPMUTE]: "Temporary mute",
  [PunishmentKind.MUTE]: "Permanent mute",
  [PunishmentKind.TEMPBAN]: "Temporary ban",
  [PunishmentKind.BAN]: "Permanent ban",
};

export function punishmentKinds(rank: number) {
  if (rank < roleRanks.helper) return [];
  const kinds = [PunishmentKind.WARN, PunishmentKind.KICK, PunishmentKind.TEMPMUTE];
  return rank < roleRanks.moderator ? kinds : [...kinds, PunishmentKind.MUTE, PunishmentKind.TEMPBAN, PunishmentKind.BAN];
}

export function temporary(kind: PunishmentKind) {
  return kind === PunishmentKind.TEMPMUTE || kind === PunishmentKind.TEMPBAN;
}

export function mayUseIP(rank: number, kind: PunishmentKind) {
  return rank >= roleRanks.senior_moderator && (kind === PunishmentKind.BAN || kind === PunishmentKind.TEMPBAN);
}

export function canResolve(report: Report, rank: number, viewer: string) {
  return rank >= roleRanks.moderator && canNote(report, rank, viewer);
}

export function canNote(report: Report, rank: number, viewer: string) {
  return report.state !== ReportState.RESOLVED && (rank >= roleRanks.admin ||
    rank >= roleRanks.helper && report.state === ReportState.CLAIMED && report.claimedBy === viewer);
}

export function punishmentActions(p: Punishment, rank: number, targetRank: number, now = Date.now()) {
  const active = !p.revokedAt && (temporary(p.kind) || p.kind === PunishmentKind.BAN || p.kind === PunishmentKind.MUTE)
    && (!p.expiresAt || timestampDate(p.expiresAt).getTime() > now);
  const revoke = active && rank >= roleRanks.moderator && rank >= p.issuerRank;
  return { revoke, extend: revoke && rank > targetRank && !!p.expiresAt && (!p.matchesIp || rank >= roleRanks.senior_moderator) };
}

function text(value: string, max: number) {
  const result = value.trim();
  if (!result || new TextEncoder().encode(result).length > max) throw new Error(`Enter between 1 and ${max} bytes of text.`);
  return result;
}

export const maxPunishmentSeconds = 3650 * 24 * 3600;

function seconds(value: string, limit: number) {
  const number = Number(value);
  if (!Number.isSafeInteger(number) || number < 1 || number > limit) {
    throw new Error(`Enter a whole number of seconds between 1 and ${limit}.`);
  }
  return number;
}

export function issueRequest(playerUuid: string, rank: number, helperMuteLimit: number, kind: PunishmentKind, fields: FormData) {
  if (!punishmentKinds(rank).includes(kind)) throw new Error("Your staff rank cannot issue that punishment.");
  const raw = (name: string) => String(fields.get(name) ?? "").trim();
  const temp = temporary(kind);
  const limit = rank === roleRanks.helper ? Math.min(maxPunishmentSeconds, helperMuteLimit) : maxPunishmentSeconds;
  const ipHash = mayUseIP(rank, kind) ? raw("ipHash") : "";
  if (ipHash && !/^[a-f0-9]{64}$/.test(ipHash)) throw new Error("Enter a 64-character lowercase hexadecimal digest.");
  return {
    playerUuid, kind, serverId: raw("serverId"), reason: text(raw("reason"), 1024), evidence: raw("evidence"), ipHash,
    duration: temp ? { seconds: BigInt(seconds(raw("duration"), limit)) } : undefined,
  };
}

export const claimRequest = (reportId: string) => ({ reportId });
export const noteRequest = (reportId: string, message: string) => ({ reportId, message: text(message, 1024) });
export const resolveRequest = (reportId: string, resolution: string) => ({ reportId, resolution: text(resolution, 1024) });
export const revokeRequest = (punishmentId: string, reason: string) => ({ punishmentId, reason: text(reason, 1024) });

export function extendRequest(p: Punishment, extra: string, reason: string) {
  if (!p.expiresAt) throw new Error("An active temporary punishment is required.");
  const expiresAt = timestampFromDate(new Date(timestampDate(p.expiresAt).getTime() + 1000 * seconds(extra, maxPunishmentSeconds)));
  return { punishmentId: p.id, expiresAt, reason: text(reason, 1024) };
}

export function rankedRequest(hold: Pick<RankedReviewHold, "serverId" | "resultId">, decision: "clear" | "confirm", reason: string) {
  return { serverId: hold.serverId, resultId: hold.resultId, decision, reason: text(reason, 512) };
}

export function evidenceUrl(value: string) {
  try {
    const url = new URL(value);
    if ((url.protocol === "https:" || url.protocol === "http:") && !url.username && !url.password) return url.href;
  } catch { /* Existing evidence can be a plain reference. */ }
}
