import { currentLanguage, translate } from "./i18n.ts";
import { timestampDate, timestampFromDate, type Timestamp } from "@bufbuild/protobuf/wkt";
import { EconomyCurrency, type EconomyMoney, type EconomyPrice, type EconomyProduct } from "./gen/nexus/v1/economy_pb.ts";

export const seasonId = "season-1";

export function formatMoney({ currency, amountMinor }: Pick<EconomyMoney, "currency" | "amountMinor">, locale: string = currentLanguage()) {
  const formatter = new Intl.NumberFormat(locale, { style: "currency", currency, currencyDisplay: "code" });
  const decimals = formatter.resolvedOptions().maximumFractionDigits ?? 0;
  const scale = 10n ** BigInt(decimals);
  const absolute = amountMinor < 0n ? -amountMinor : amountMinor;
  const whole = absolute / scale;
  const signed = amountMinor < 0n ? whole === 0n ? -0 : -whole : whole;
  const fraction = new Intl.NumberFormat(locale, { useGrouping: false, minimumIntegerDigits: Math.max(1, decimals) })
    .format(absolute % scale);
  return formatter.formatToParts(signed).map(({ type, value }) => type === "fraction" ? fraction : value).join("");
}

export function virtualPrice(amount: bigint, currency: EconomyCurrency) {
  const unit = currency === EconomyCurrency.GEMS ? "gem" : "coin";
  return `${amount.toLocaleString(currentLanguage())} ${translate(new Intl.PluralRules(currentLanguage()).select(Number(amount)) === "one" ? unit : unit + "s")}`;
}

export type PaymentMethod = "stripe" | EconomyCurrency.COINS | EconomyCurrency.GEMS;

export function priceOptions(price?: EconomyPrice): { method: PaymentMethod; label: string }[] {
  if (!price) return [];
  const options: ReturnType<typeof priceOptions> = [];
  if (price.realMoney && /^[a-z]{3}$/i.test(price.realMoney.currency) && price.realMoney.amountMinor > 0n) {
    options.push({ method: "stripe", label: formatMoney(price.realMoney) + (price.monthlySubscription ? " / " + translate("month") : "") });
  }
  if (price.gems > 0n) options.push({ method: EconomyCurrency.GEMS, label: virtualPrice(price.gems, EconomyCurrency.GEMS) });
  if (price.coins > 0n) options.push({ method: EconomyCurrency.COINS, label: virtualPrice(price.coins, EconomyCurrency.COINS) });
  return options;
}

export function availability(product: EconomyProduct, now = new Date()) {
  const at = timestampFromDate(now);
  const reached = (date: Timestamp) => at.seconds > date.seconds || (at.seconds === date.seconds && at.nanos >= date.nanos);
  if (product.availableUntil && reached(product.availableUntil)) return "ended";
  if (product.availableFrom && !reached(product.availableFrom)) return "upcoming";
  return "available";
}

export function dateLabel(date?: Timestamp) {
  return date ? new Intl.DateTimeFormat(currentLanguage(), { dateStyle: "medium", timeZone: "UTC" }).format(timestampDate(date)) : "—";
}

export function displayLabel(value: string) {
  return value.replace(/[_.-]/g, " ").replace(/\b\w/g, (letter) => letter.toUpperCase());
}

export function canViewRevenue(roles?: readonly string[]) {
  return roles?.some((role) => role === "admin" || role === "owner") ?? false;
}

export function equipRequest(item: { itemId: string; slot: string }, equipped: Readonly<Record<string, string>>) {
  return equipped[item.slot] === item.itemId
    ? { method: "unequipItem", input: { slot: item.slot } } as const
    : { method: "equipItem", input: { itemId: item.itemId } } as const;
}

export async function buildCheckout(input: {
  product: EconomyProduct;
  idempotencyKey: string;
  method: PaymentMethod;
  creatorCode: string;
  currentCreatorCode: string;
  recipient: string;
  playerUuid: string;
}, resolve: (name: string) => Promise<string | undefined>) {
  const name = input.recipient.trim();
  if (name && !/^[A-Za-z0-9_]{1,16}$/.test(name)) throw new Error("Enter a valid Minecraft name.");
  if (name && input.method === "stripe") throw new Error("Choose a wallet payment to send this gift.");
  const recipientUuid = name ? await resolve(name) : undefined;
  if (name && !recipientUuid) throw new Error("That Minecraft player could not be found.");
  if (recipientUuid === input.playerUuid) throw new Error("Choose a different Minecraft player to send a gift.");
  const creatorCode = input.creatorCode.trim();
  const referral = creatorCode.toLowerCase() === input.currentCreatorCode.toLowerCase() ? undefined : { code: creatorCode };
  const base = { productId: input.product.id, idempotencyKey: input.idempotencyKey };
  if (input.method === "stripe") return { method: "createEconomyCheckout", request: base, referral } as const;
  const request = { ...base, currency: input.method };
  return recipientUuid
    ? { method: "giftProduct", request: { ...request, recipientUuid, expectedProduct: input.product }, referral } as const
    : { method: "purchaseProduct", request: { ...request, expectedProduct: input.product }, referral } as const;
}
