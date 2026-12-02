import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import ts from "typescript";
import { test } from "node:test";
import { alternateLanguages, languages, localizedPath, negotiateLanguage, supportedLanguage } from "./locale-selection.ts";
import { currentLanguage, dictionaries, setLanguage, translate } from "./i18n.ts";
import { formatMoney, virtualPrice } from "./store-model.ts";
import { EconomyCurrency } from "./gen/nexus/v1/economy_pb.ts";

test("negotiation honors quality, exclusion, regional variants and English fallback", () => {
  assert.equal(negotiateLanguage("ja, de-CH;q=0.7, es-MX;q=0.9"), "es-ES");
  assert.equal(negotiateLanguage("de;q=0, pt-PT;q=0.6, fr;q=bad"), "pt-BR");
  assert.equal(negotiateLanguage("ja, zh"), "en-US");
  assert.equal(supportedLanguage("fr_CA"), "fr-FR");
  assert.equal(supportedLanguage("auto"), undefined);
});

test("each alternate is usable and excludes unrelated query parameters", () => {
  const urls = alternateLanguages("https://example.test/store?checkout=test#main");
  assert.deepEqual(urls.map(({ lang }) => lang), ["x-default", ...languages]);
  for (const { lang, href } of urls.slice(1)) {
    const url = new URL(href);
    assert.equal(url.pathname, localizedPath("/store", supportedLanguage(lang)!));
    assert.equal(url.search, "");
    assert.equal(url.hash, "");
  }
  assert.deepEqual(alternateLanguages("https://example.test/terms").map((x) => x.lang), ["x-default", "en-US"]);
});

// English text in application code is the source. Literal calls discover new messages even
// before a translator sees them. Data-driven labels are also validated against their source.
function sourceMessages() {
  const directory = new URL("./", import.meta.url);
  const known = new Set<string>();
  const required = new Set<string>();
  function argument(node: ts.Expression) {
    if (ts.isStringLiteralLike(node)) required.add(node.text);
    if (ts.isConditionalExpression(node)) {
      argument(node.whenTrue);
      argument(node.whenFalse);
    }
  }
  for (const file of readdirSync(directory).filter((path) => /\.tsx?$/.test(path) && !path.endsWith(".test.ts"))) {
    const source = ts.createSourceFile(file, readFileSync(new URL(file, directory), "utf8"), ts.ScriptTarget.Latest, true);
    function visit(node: ts.Node) {
      if (ts.isStringLiteralLike(node)) known.add(node.text);
      if (ts.isCallExpression(node) && ts.isIdentifier(node.expression) && ["t", "translate"].includes(node.expression.text)
          && node.arguments.length > 0) argument(node.arguments[0]);
      ts.forEachChild(node, visit);
    }
    visit(source);
  }
  return { known, required };
}

test("catalogs reference English source keys, report missing labels and preserve named placeholders", () => {
  const { known, required } = sourceMessages();
  for (const dictionary of Object.values(dictionaries)) {
    for (const key of Object.keys(dictionary)) required.add(key);
  }
  for (const [locale, dictionary] of Object.entries(dictionaries)) {
    const missing = [...required].filter((key) => !Object.hasOwn(dictionary, key)).sort();
    console.info(`web ${locale} ${Object.keys(dictionary).length}/${required.size}` +
      (missing.length ? ` WARNING missing ${missing.join(", ")}` : ""));
    for (const [source, target] of Object.entries(dictionary)) {
      assert.ok(known.has(source), `Unknown ${locale} key: ${source}`);
      assert.ok(target.trim(), source);
      assert.deepEqual((target.match(/\{\w+\}/g) ?? []).sort(), (source.match(/\{\w+\}/g) ?? []).sort(), source);
    }
  }
  assert.equal(translate("Store", "es-ES"), "Tienda");
  assert.equal(translate("A new string", "fr-FR"), "A new string");
  assert.equal(translate("{name}", "de-DE", { name: "<Steve>" }), "<Steve>");
});

test("store prices follow the selected language and keep the configured currency", () => {
  const previous = currentLanguage();
  try {
    setLanguage("de-DE");
    assert.equal(formatMoney({ currency: "BRL", amountMinor: 123456n }),
      new Intl.NumberFormat("de-DE", { currency: "BRL", style: "currency", currencyDisplay: "code" }).format(1234.56));
    setLanguage("fr-FR");
    assert.equal(virtualPrice(0n, EconomyCurrency.GEMS), "0 gemme");
    setLanguage("pt-BR");
    assert.equal(virtualPrice(1234n, EconomyCurrency.COINS), "1.234 moedas");
  } finally { setLanguage(previous); }
});
