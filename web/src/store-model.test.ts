import assert from "node:assert/strict";
import { test } from "node:test";
import { create } from "@bufbuild/protobuf";
import { EconomyCurrency, EconomyPriceSchema, EconomyProductSchema } from "./gen/nexus/v1/economy_pb.ts";
import { buildCheckout, canViewRevenue, equipRequest, formatMoney, priceOptions } from "./store-model.ts";

test("the price shows all supported alternatives, currency and subscription period", () => {
  const price = create(EconomyPriceSchema, {
    realMoney: { currency: "usd", amountMinor: 1250n }, coins: 2000n, gems: 1n, monthlySubscription: true,
  });
  assert.deepEqual(priceOptions(price).map(({ label }) => label.replace(/\u00a0/g, " ")), ["USD 12.50 / month", "1 gem", "2,000 coins"]);
  assert.deepEqual(priceOptions(create(EconomyPriceSchema)), []);
});

test("minor units format exactly for zero-, two- and three-decimal currencies", () => {
  const money = (currency: string, amountMinor: bigint) => formatMoney({ currency, amountMinor }).replace(/\u00a0/g, " ");
  assert.equal(money("jpy", 1250n), "JPY 1,250");
  assert.equal(money("kwd", 12n), "KWD 0.012");
  assert.equal(money("usd", -2n), "-USD 0.02");
  assert.equal(money("usd", 987654321987654321n), "USD 9,876,543,219,876,543.21");
});

const reviewedProduct = create(EconomyProductSchema, { id: "aurora-crown", price: { gems: 75n } });

const intent = {
  product: reviewedProduct, method: EconomyCurrency.GEMS as const, idempotencyKey: "test-checkout",
  creatorCode: " QUARTZ ", currentCreatorCode: "cedar", recipient: "", playerUuid: "buyer",
};

test("Stripe checkout keeps the creator update separate from the order request", async () => {
  const request = await buildCheckout({ ...intent, product: create(EconomyProductSchema, { id: "gems-500" }), method: "stripe" }, async () => assert.fail("unexpected name lookup"));
  assert.deepEqual(request, {
    method: "createEconomyCheckout", request: { productId: "gems-500", idempotencyKey: "test-checkout" }, referral: { code: "QUARTZ" },
  });
  const repeat = await buildCheckout({ ...intent, currentCreatorCode: "quartz" }, async () => undefined);
  assert.equal(repeat.referral, undefined);
  const cleared = await buildCheckout({ ...intent, creatorCode: "" }, async () => undefined);
  assert.deepEqual(cleared.referral, { code: "" });
});

test("wallet self-purchases send the catalog entry the player reviewed", async () => {
  const input = await buildCheckout(intent, async () => assert.fail("unexpected name lookup"));
  assert.deepEqual(input, { method: "purchaseProduct",
    request: { productId: "aurora-crown", idempotencyKey: "test-checkout", currency: EconomyCurrency.GEMS, expectedProduct: reviewedProduct },
    referral: { code: "QUARTZ" },
  });
});

test("wallet gifts resolve the Minecraft name and keep the selected currency and retry key", async () => {
  const request = await buildCheckout({ ...intent, recipient: " MossyPixel " }, async (name) => {
    assert.equal(name, "MossyPixel");
    return "recipient";
  });
  assert.deepEqual(request, { method: "giftProduct",
    request: { productId: "aurora-crown", currency: EconomyCurrency.GEMS, idempotencyKey: "test-checkout",
      recipientUuid: "recipient", expectedProduct: intent.product },
    referral: { code: "QUARTZ" } });
  await assert.rejects(buildCheckout({ ...intent, recipient: "CedarFox" }, async () => "buyer"), /different Minecraft player/);
  await assert.rejects(buildCheckout({ ...intent, recipient: "Unknown" }, async () => undefined), /could not be found/);
  await assert.rejects(buildCheckout({ ...intent, recipient: "<bad>" }, async () => undefined), /valid Minecraft name/);
  await assert.rejects(buildCheckout({ ...intent, method: "stripe", recipient: "MossyPixel" }, async () => undefined), /wallet payment/);
});

test("equip and unequip choose by the server's current item for that slot", () => {
  const active = { kill_effect: "starlight", title: "explorer-badge" };
  assert.deepEqual(equipRequest({ itemId: "ember-burst", slot: "kill_effect" }, active), {
    method: "equipItem", input: { itemId: "ember-burst" },
  });
  assert.deepEqual(equipRequest({ itemId: "starlight", slot: "kill_effect" }, active), {
    method: "unequipItem", input: { slot: "kill_effect" },
  });
});

test("the Revenue route and navigation gate accept only owner and admin roles", () => {
  for (const roles of [undefined, [], ["moderator"], ["senior_moderator", "host"], ["supporter", "media"], ["Admin"]]) {
    assert.equal(canViewRevenue(roles), false);
  }
  assert.equal(canViewRevenue(["admin"]), true);
  assert.equal(canViewRevenue(["owner", "builder"]), true);
});
