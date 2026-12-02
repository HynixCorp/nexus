import assert from "node:assert/strict";
import { test } from "node:test";
import { sourceOfferHref } from "./source-offer.ts";

test("the source offer uses the chart-backed endpoint in production and upstream locally", () => {
  assert.equal(sourceOfferHref(undefined, false), "/source");
  assert.equal(sourceOfferHref(undefined, true), "https://github.com/HynixCorp/nexus");
});

test("a static dashboard can publish an explicit source revision", () => {
  const revision = "https://code.example/nexus/tree/cb97";
  assert.equal(sourceOfferHref(revision, false), revision);
  for (const invalid of ["/external", "javascript:alert(1)", "https://user@code.example/nexus"]) {
    assert.equal(sourceOfferHref(invalid, false), "/source");
  }
});
