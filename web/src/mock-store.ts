import { create, equals, fromJson, type JsonValue } from "@bufbuild/protobuf";
import { timestampFromDate } from "@bufbuild/protobuf/wkt";
import { Code, ConnectError, type ConnectRouter } from "@connectrpc/connect";
import canonicalItems from "../../features/cosmetics/src/main/resources/economy-products.json?raw";
import { EconomyCurrency, EconomyProductKind as Kind, EconomyProductSchema, EconomyService, type EconomyProduct } from "./gen/nexus/v1/economy_pb";
import { availability, canViewRevenue, seasonId } from "./store-model";

export const demoDay = 86_400_000;
export const demoPlayer = { uuid: "b9da4a27-e79e-45ef-a94c-7024e06503e9", name: "CedarFox" };
const fixedCosmetics = (JSON.parse(canonicalItems) as JsonValue[]).map((item) => fromJson(EconomyProductSchema, item));
const stamp = (time: number) => timestampFromDate(new Date(time));
const usd = (amountMinor: bigint) => ({ currency: "usd", amountMinor });
const lantern = {
  rankId: "lantern", displayName: "Lantern", prefix: "<gold>[Lantern]</gold> ", chatColor: "gold",
  monthlyGems: 100n, queuePriority: false, extraPrivateGameSlots: 1, extraSavedKitLayouts: 3,
};
const beacon = {
  rankId: "beacon", displayName: "Beacon", prefix: "<aqua>[Beacon]</aqua> ", chatColor: "aqua",
  monthlyGems: 250n, queuePriority: true, extraPrivateGameSlots: 2, extraSavedKitLayouts: 6,
};
const demoProducts: EconomyProduct[] = [
  create(EconomyProductSchema, { id: "lantern-monthly", displayName: "Lantern Monthly",
    kind: Kind.SUPPORTER_RANK, price: { realMoney: usd(399n), monthlySubscription: true }, supporter: lantern }),
  create(EconomyProductSchema, { id: "lantern-lifetime", displayName: "Lantern Lifetime",
    kind: Kind.SUPPORTER_RANK, price: { realMoney: usd(3499n), gems: 3500n }, supporter: lantern }),
  create(EconomyProductSchema, { id: "beacon-monthly", displayName: "Beacon Monthly",
    kind: Kind.SUPPORTER_RANK, price: { realMoney: usd(799n), monthlySubscription: true }, supporter: beacon }),
  create(EconomyProductSchema, { id: "beacon-lifetime", displayName: "Beacon Lifetime",
    kind: Kind.SUPPORTER_RANK, price: { realMoney: usd(7499n), gems: 7500n }, supporter: beacon }),
  ...[[500, 499], [1100, 999], [2500, 1999]].map(([gems, cents]) => create(EconomyProductSchema, {
    id: `gems-${gems}`, displayName: `${gems.toLocaleString("en-US")} gems`, description: "Add a fixed gem balance to your Nexus wallet.",
    kind: Kind.GEM_PACK, packGems: BigInt(gems), price: { realMoney: usd(BigInt(cents)) },
  })),
  create(EconomyProductSchema, { id: "starlight-set", displayName: "Starlight Set", description: "A matching finish for eliminations, arrows and celebrations.",
    kind: Kind.BUNDLE, price: { gems: 225n }, itemIds: ["starlight", "comet-tail", "star-struck"], giftable: true }),
  create(EconomyProductSchema, { id: "winter-lights", displayName: "Winter Lights", description: "Snowy trails, glass and an aurora for your next win.",
    kind: Kind.BUNDLE, price: { gems: 160n }, itemIds: ["frost-shot", "sea-glass", "aurora-crown"], giftable: true,
    availableUntil: stamp(Date.now() + 14 * demoDay) }),
  create(EconomyProductSchema, { id: "spring-blooms", displayName: "Spring Blooms", description: "A collection of petals and woodland companions.",
    kind: Kind.BUNDLE, price: { gems: 100n }, itemIds: ["petal-pop", "bloom-buddy", "petal-steps"], giftable: true,
    availableFrom: stamp(Date.now() + 18 * demoDay), availableUntil: stamp(Date.now() + 45 * demoDay) }),
  create(EconomyProductSchema, { id: "season-1-premium", displayName: "Season 1 Premium Pass", description: "Unlock the fixed premium reward track for Season 1. Earn tier XP by playing.",
    kind: Kind.BATTLE_PASS, price: { gems: 650n, realMoney: usd(699n) }, seasonId }),
  ...fixedCosmetics,
];

type DemoOrder = {
  id: string; productId: string; at: number; key?: string; recipientUuid?: string;
  amount: number; currency?: EconomyCurrency; refunded?: number;
};
type PendingOrder = { productId: string; status: "pending" | "complete" | "canceled" };
type StoreState = {
  coins: number; gems: number; code: string; items: string[]; equipped: Record<string, string>;
  rank: string; pass: boolean; claimed: string[]; orders: DemoOrder[]; checkout: Record<string, PendingOrder>;
};
type DemoAccess = {
  signedIn: () => void;
  viewerRoles: () => string[];
  read: (key: string) => string | null;
  write: (key: string, value: string) => void;
};

const storageKey = "nexus:demo-economy";
const seed: StoreState = {
  coins: 2460, gems: 890, code: "CEDAR", items: ["mint-chat", "sea-glass", "lantern-sprite", "petal-pop", "ember-burst"],
  equipped: { chat_color: "mint-chat", kill_effect: "ember-burst" }, rank: "lantern", pass: false,
  claimed: ["1/1"], checkout: {},
  orders: [
    { id: "demo-order-103", productId: "gems-1100", amount: 999, at: Date.now() - 3 * demoDay },
    { id: "demo-order-102", productId: "lantern-sprite", amount: 15, currency: EconomyCurrency.GEMS, at: Date.now() - 6 * demoDay },
    { id: "demo-order-101", productId: "gems-500", amount: 499, refunded: 499, at: Date.now() - 9 * demoDay },
  ],
};

export function createMockStore(access: DemoAccess) {
  function readState(): StoreState {
    try {
      const saved = access.read(storageKey);
      if (saved) {
        const state = JSON.parse(saved) as StoreState;
        const legacy = new Map([["supporter", "lantern"], ["champion", "beacon"]]);
        state.rank = legacy.get(state.rank) ?? state.rank;
        for (const entry of [...state.orders, ...Object.values(state.checkout)]) {
          const rank = legacy.get(entry.productId);
          if (rank) entry.productId = `${rank}-monthly`;
        }
        return state;
      }
    } catch { /* A fresh demo uses the seed. */ }
    return structuredClone(seed);
  }

  function save(state: StoreState) {
    access.write(storageKey, JSON.stringify(state));
  }

  function account() {
    access.signedIn();
    return readState();
  }

  function admin() {
    access.signedIn();
    if (!canViewRevenue(access.viewerRoles())) throw new ConnectError("Revenue requires an admin or owner role.", Code.PermissionDenied);
  }

  const playerUuid = demoPlayer.uuid;
  const wallet = (state: StoreState) => ({ playerUuid, coins: BigInt(state.coins), gems: BigInt(state.gems), creatorCode: state.code });
  const loadout = (state: StoreState) => ({ playerUuid, equipped: state.equipped });
  const findItem = (id: string) => fixedCosmetics.find((product) => product.id === id);
  const purchase = (entry: DemoOrder) => ({
    id: entry.id, productId: entry.productId, playerUuid, recipientUuid: entry.recipientUuid || playerUuid,
    purchasedAt: stamp(entry.at), currency: entry.currency ?? EconomyCurrency.UNSPECIFIED,
    amount: entry.currency ? BigInt(entry.amount) : 0n,
    realMoney: entry.currency ? undefined : usd(BigInt(entry.amount)),
    refundedMinor: BigInt(entry.refunded ?? 0), reversed: entry.refunded === entry.amount,
  });

  function offer(id: string) {
    const product = demoProducts.find((item) => item.id === id);
    if (!product || availability(product) !== "available") throw new ConnectError("This offer is unavailable.", Code.NotFound);
    return product;
  }

  function grant(state: StoreState, product: EconomyProduct) {
    if (product.kind === Kind.GEM_PACK) state.gems += Number(product.packGems);
    if (product.kind === Kind.SUPPORTER_RANK) state.rank = product.supporter?.rankId || "";
    if (product.kind === Kind.BATTLE_PASS) state.pass = true;
    state.items = [...new Set([...state.items, ...(product.kind === Kind.COSMETIC ? [product.id] : product.itemIds)])];
  }

  function buy(id: string, currency: EconomyCurrency, key: string, recipientUuid?: string, expectedProduct?: EconomyProduct) {
    const state = account();
    const existing = state.orders.find((order) => order.key === key);
    if (existing) {
      if (existing.productId !== id || existing.currency !== currency || existing.recipientUuid !== recipientUuid) throw new ConnectError("This checkout key is already in use.", Code.AlreadyExists);
      return { purchase: purchase(existing), wallet: wallet(state) };
    }
    const product = offer(id);
    if (expectedProduct && !equals(EconomyProductSchema, product, expectedProduct)) {
      throw new ConnectError("This offer changed. Review the current price and try again.", Code.FailedPrecondition);
    }
    if (recipientUuid && (recipientUuid === playerUuid || !product.giftable)) throw new ConnectError("This gift is unavailable.", Code.InvalidArgument);
    const balanceKey = currency === EconomyCurrency.GEMS ? "gems" : currency === EconomyCurrency.COINS ? "coins" : undefined;
    const amount = balanceKey ? Number(product.price?.[balanceKey] ?? 0n) : 0;
    if (!balanceKey || amount <= 0) throw new ConnectError("Choose an available currency.", Code.InvalidArgument);
    if (state[balanceKey] < amount) throw new ConnectError(`Your ${balanceKey} balance is too low.`, Code.FailedPrecondition);
    if (!recipientUuid && (state.items.includes(id) || (product.kind === Kind.BATTLE_PASS && state.pass))) throw new ConnectError("You already own this product.", Code.AlreadyExists);
    state[balanceKey] -= amount;
    if (!recipientUuid) grant(state, product);
    const order = { id: `demo-${crypto.randomUUID().slice(0, 8)}`, productId: id, at: Date.now(), key, recipientUuid, currency, amount };
    state.orders.unshift(order);
    save(state);
    return { purchase: purchase(order), wallet: wallet(state) };
  }

  function mount(router: ConnectRouter) {
    router.service(EconomyService, {
      listCatalog: ({ includeUnavailable }) => ({ checkoutEnabled: true, products: demoProducts.filter((product) => includeUnavailable || availability(product) === "available") }),
      getWallet: () => ({ wallet: wallet(account()) }),
      getEntitlements: () => {
        const state = account();
        return { entitlements: { playerUuid, supporter: demoProducts.find((product) => product.supporter?.rankId === state.rank)?.supporter, premiumSeasonIds: state.pass ? [seasonId] : [] } };
      },
      getInventory: () => ({ items: account().items.flatMap((itemId) => {
        const item = findItem(itemId);
        return item ? [{ itemId, slot: item.slot, acquiredAt: stamp(Date.now() - demoDay) }] : [];
      }) }),
      getLoadout: () => ({ loadout: loadout(account()) }),
      equipItem: ({ itemId }) => {
        const state = account();
        const item = findItem(itemId);
        if (!item || !state.items.includes(itemId)) throw new ConnectError("You do not own this item.", Code.FailedPrecondition);
        state.equipped[item.slot] = item.id;
        save(state);
        return { loadout: loadout(state) };
      },
      unequipItem: ({ slot }) => {
        const state = account();
        delete state.equipped[slot];
        save(state);
        return { loadout: loadout(state) };
      },
      setCreatorCode: ({ code }) => {
        const state = account();
        code = code.trim().toUpperCase();
        if (code && !["CEDAR", "QUARTZ", "MOSSLIVE"].includes(code)) throw new ConnectError("Unknown creator code. Try QUARTZ in the demo.", Code.NotFound);
        state.code = code;
        save(state);
        return { code };
      },
      purchaseProduct: ({ productId, currency, idempotencyKey, expectedProduct }) => buy(productId, currency, idempotencyKey, undefined, expectedProduct),
      giftProduct: ({ productId, currency, idempotencyKey, recipientUuid }) => buy(productId, currency, idempotencyKey, recipientUuid),
      createEconomyCheckout: ({ productId, idempotencyKey }) => {
        const state = account();
        const product = offer(productId);
        if (!product.price?.realMoney) throw new ConnectError("Card payment is unavailable for this product.", Code.InvalidArgument);
        const existing = state.checkout[idempotencyKey];
        if (existing && existing.productId !== productId) throw new ConnectError("This checkout key is already in use.", Code.AlreadyExists);
        if (!existing) {
          state.checkout[idempotencyKey] = { productId, status: "pending" };
          save(state);
        }
        return { checkoutUrl: `/store/checkout?status=demo&key=${encodeURIComponent(idempotencyKey)}` };
      },
      listEconomyPurchases: ({ pageSize, pageToken }) => {
        const start = Number(pageToken) || 0;
        const orders = account().orders;
        const end = start + (pageSize || 20);
        return { purchases: orders.slice(start, end).map(purchase), nextPageToken: end < orders.length ? String(end) : "" };
      },
      getCreatorPayouts: () => {
        admin();
        return { payouts: [
          { creatorCode: "QUARTZ", currency: "usd", grossMinor: 17495n, refundedMinor: 499n, payoutMinor: 2549n },
          { creatorCode: "CEDAR", currency: "usd", grossMinor: 12485n, refundedMinor: 0n, payoutMinor: 1873n },
          { creatorCode: "MOSSLIVE", currency: "usd", grossMinor: 6492n, refundedMinor: 999n, payoutMinor: 824n },
        ] };
      },
    });
  }

  function finishCheckout(key: string, complete: boolean) {
    const state = account();
    if (!Object.hasOwn(state.checkout, key)) throw new ConnectError("This checkout session is unavailable.", Code.NotFound);
    const entry = state.checkout[key];
    if (entry.status !== "pending") return entry.status;
    const product = offer(entry.productId);
    if (complete) {
      grant(state, product);
      state.orders.unshift({ id: `demo-${crypto.randomUUID().slice(0, 8)}`, productId: product.id, amount: Number(product.price?.realMoney?.amountMinor), at: Date.now() });
    }
    entry.status = complete ? "complete" : "canceled";
    save(state);
    return entry.status;
  }

  return { mount, admin, account, readState, save, finishCheckout };
}
