# Nexus localization

Nexus ships English (`en_US`), Spanish (`es_ES`), Brazilian Portuguese (`pt_BR`), French (`fr_FR`) and German (`de_DE`). Web URLs and HTML use BCP 47 tags such as `pt-BR`.

## Choosing a language

Paper uses the language sent by the Minecraft client. Open the language book in the lobby profile menu or type `/language` to see the choices in their own languages. For example, `/language pt_BR` selects Brazilian Portuguese. `/language auto` follows Minecraft again. A managed server reads the player’s preference asynchronously on join. While it loads, the client language applies. Standalone Paper keeps a manual choice for the current connection.

A browser uses an explicit `?lang=fr-FR` link first, then the signed-in player’s saved choice, then the browser’s saved choice, followed by browser negotiation and English. The language switcher stores a choice under `nexus:language` in local storage. In live mode it also saves the choice to the signed-in account. If the network save fails, the switcher reports the failure and the device keeps the selection. Demo mode uses browser storage.

Paper and the live dashboard share the preference namespace `ui.locale`. Slot zero holds the UTF-8 bytes of a locale code, or `auto` for automatic selection. Both writers use versioned writes. The control plane authorizes a web session for its own player and managed workload credentials for a player currently on that workload. See [network preferences](preferences.md).

Velocity uses the effective client language for commands and messages sent to a connected player. Each recipient of a localized broadcast gets their own rendering. The console and server-list pings use English because they have no player locale. Items created once for a world, server-authored names, player chat and external service error details can also appear in their original language.

## Adding a game or proxy message

1. Add the English text to the owning module’s `src/main/resources/lang/en_US.yml`. Keep YAML keys stable. Paper’s shared game templates live in `platform/game-api/src/main/resources/nexus-game/lang`; the core language command’s templates live in `platform/paper-core/src/main/resources/nexus-language/lang`. Velocity uses flat keys.
2. Add the same key to each sibling locale file. Use UTF-8 and quote the value. Keep MiniMessage formatting, click actions, commands and their arguments, and substitutions such as `<player>` or `{count}`. Move a substitution wherever the translation needs it. Retain explicit closing tags, repeated parameters, brand names and established game names.
3. Render for the receiving player. Use `Messages.translate(player, key, ...)` or `Messages.send(player, key, ...)`. Supply player-controlled strings with `Placeholder.unparsed`. For a group, render once per recipient. For Paper operator overrides, place individual keys in the plugin data directory under `lang/<locale>.yml`. Run `/nexus reload lang` to reload registered bundles.
4. Check the translation in its actual context. A shop item, a death notice and a verb on a button can require different words for the same English phrase.

Paper tries the client region, the plain language, the bundled region for that language and finally English for each key. A client using Mexican Spanish can therefore read a server’s `es_MX.yml` overrides and receive `es_ES.yml` for the remaining keys.

### Counts

Use `messages.plural(player, "queue.players", count)` for integer counts. Add every form used by any shipped translation to the English schema. For example, an English bundle can define these forms for translations that distinguish whole millions.

```yaml
queue:
  players:
    one: '<count> player'
    many: '<count> players'
    other: '<count> players'
```

The renderer chooses `one`, `many` or `other` using the language of the bundle that supplies the text. A missing category falls back to that bundle’s `other`. The renderer inserts a locale-formatted `<count>`. French and Brazilian Portuguese use the singular form for zero.

## Adding a dashboard message

Use `const { t } = useLanguage()` in the component and pass the complete phrase, such as `t("Gift sent to {name}.", { name })`. English source strings double as keys. Add an entry to each JSON object under `web/src/locales/`. Prefer one message with named placeholders when languages can reorder words. Apply `t` to accessible names, status announcements and labels stored in arrays as well as visible headings.

The Vite development and preview servers negotiate the HTTP `Accept-Language` header on HTML requests. For a production static host, a request handler can use `negotiateLanguage` from `web/src/locale-selection.ts`, add `Vary: Accept-Language` and set the first-party cookie `nexus_browser_locale=<supported BCP 47 tag>; Path=/; SameSite=Lax` on the HTML response. Without a header-aware host, the application uses `navigator.languages`. Public routes are prerendered per locale under `/en`, `/es`, `/pt-BR`, `/fr` and `/de`, so their HTML already carries the localized text, `lang`, canonical URL and `hreflang` alternates (including `x-default`) before JavaScript runs; React hydrates the existing markup. Dynamic pages (profiles, guilds, brackets) ship a localized shell and load live data after hydration. Private pages omit alternates. See [web prerendering](web.md) for the route list and hosting rules.

Store prices use the catalog currency and its minor-unit precision. Use `formatMoney` for money and `virtualPrice` for coins and gems. Keep policy documents in English until their owner provides a reviewed translation. Terms, refunds and privacy pages mark the text as English, display a localized language notice and advertise only an English policy alternate.

## Checking a change

Run the catalog audit from the repository root.

```sh
./gradlew translationCoverage
./gradlew :platform:paper-core:build :proxy:velocity:build
(cd web && pnpm test && pnpm build)
(cd services && go test ./internal/preferences)
```

The Gradle report prints translated and English key counts for every module and market. Missing files and keys produce warnings with the missing key names. Invalid YAML, unknown keys, changed placeholders or command names, and broken explicit tag nesting fail the check. The web test reports coverage for source strings, validates substitutions and checks language negotiation, public alternates and price formatting. Structural checks cannot verify wording or how a translated label reads in a particular menu.

### Checking a Minecraft client

The current `tools/bots` harness has no locale option or scenario step for sending client-language settings. The Mac mini Spanish-client scenario was therefore not run for this change. A manual check exercises the same path:

1. Set Minecraft Java Edition’s language to Español (España) and connect through Velocity to a managed Nexus lobby.
2. Run `/language auto`, then `/language`. Verify the heading **Idioma** and the entry **Usar el idioma de Minecraft**. Open the lobby profile menu and verify that its language book has the same localized title.
3. Select Français, reconnect to another managed Paper server and open `/language` again. The heading should now read **Langue**. Sign into the dashboard with the same player and check the switcher.
4. Choose Deutsch on the dashboard, reconnect to Paper and verify the German heading. Restore automatic selection with `/language auto`. On a client still set to Spanish, the heading should return to **Idioma**.
