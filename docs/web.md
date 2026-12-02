# Nexus web dashboard

The Nexus website includes the storefront, public games and profiles, the server directory, and account tools. The account navigation connects the wallet, inventory, purchase history, hosting plans, and server management. Server rules come from the same templates as the lobby. The control plane owns server lifecycle, visibility, DNS verification, and quota enforcement.

## Run locally

Use Node.js 24 and pnpm 12.25.1.

```sh
cd web
pnpm install --frozen-lockfile
pnpm dev
```

Open `http://localhost:5173`. The development server uses a seeded Connect transport. Sign in with demo code `NEXUS7` or the simulated Microsoft button. The demo saves changes in browser storage, so use a fresh browser profile to start over. Hosting checkouts update the demo plan. Store checkouts let you simulate a completed or canceled payment. Both stay in the browser and make zero Stripe requests.

The seeded player owns four worlds on a Plus plan, so the newest one starts out paused. Choosing Pro on the plans page resumes it. A custom domain is "verified" after about 20 seconds, a hostname that starts with `pending.` stays unverified to show the lease, and one that starts with `taken.` is filed as a challenge. Verified domains beyond the plan's limit (Plus: 3) show as paused. The seeded player is an admin and sees the Staff panel and role directory. Look up `ValeRunner` to try punishment history, a linked account, a chat report and a NexusGuard hold. The mock also has audit entries, an official realm and live fleet counts.

Try a gem pack to see the checkout return and purchase history. On a giftable product such as **Starlight Set**, select a wallet payment and enter `MossyPixel` as the recipient. `QUARTZ` is a valid demo creator code. The demo uses the [cosmetics catalog](../features/cosmetics/src/main/resources/economy-products.json) for the gallery and seeds its own offers, season progress, guilds, and revenue.

For a real API, first mount the Go packages as described below, then use the Vite proxy:

```sh
cd web
VITE_NEXUS_MOCK=false NEXUS_DEV_CONTROLPLANE_URL=http://localhost:8080 \
  VITE_NEXUS_PLAY_DOMAIN=play.example.test pnpm dev
```

Set `NEXUS_WEB_ORIGIN=http://localhost:5173` on the API. The browser always sends Connect requests to its own origin. Vite forwards the original path, Origin header and cookies. Use `localhost` consistently. Register the loopback callback with Microsoft if testing that flow against the provider.

## Configuration

| Variable | Where | Purpose |
| --- | --- | --- |
| `VITE_NEXUS_PLAY_DOMAIN` | Web build and Vite dev server | Minecraft join domain, e.g. `play.example.test`. Match the control plane’s `NEXUS_PLAY_DOMAIN`. |
| `VITE_NEXUS_SITE_URL` | Web build | Public HTTP(S) origin for canonical URLs, Open Graph shares, and the generated sitemap. Use the production HTTPS origin. |
| `VITE_NEXUS_OPERATOR_NAME`, `VITE_NEXUS_SUPPORT_EMAIL` | Web build | Operator name and support address for the terms, refunds, and privacy pages. Set both before publishing those policies. |
| `VITE_NEXUS_MOCK` | Vite dev server | Defaults to seeded data. Set `false` for the real API. Production builds always use the real API. |
| `NEXUS_DEV_CONTROLPLANE_URL` | Vite dev server | Proxy target. Defaults to `http://localhost:8080`. |
| `NEXUS_WEB_ORIGIN` | Go | Exact browser origin without a trailing slash. Production requires HTTPS. |
| `NEXUS_WEB_TRUSTED_PROXY_CIDRS` | Go | Comma-separated trusted reverse proxies that append or replace X-Forwarded-For: CIDRs, IP addresses, or DNS names re-resolved every 30 seconds (a failed lookup keeps the last answer). Empty trusts only the TCP peer. Chart value `auth.web.trustedProxyCIDRs`. See [Trusted proxies](#trusted-proxies). |
| `NEXUS_WEB_JWT_PRIVATE_KEY_FILE` | Go startup wiring | Suggested variable for the web Ed25519 signing key. Use a separate key from service credentials and share it across serving instances. The auth constructor receives this key explicitly. |
| `NEXUS_MICROSOFT_CLIENT_ID`, `NEXUS_MICROSOFT_CLIENT_SECRET` | Go | Both enable Microsoft sign-in. Leave both empty for link-code-only sign-in. |
| `NEXUS_STRIPE_ENABLED` | Go | Boolean flag, defaults to false. |
| `NEXUS_STRIPE_SECRET_KEY`, `NEXUS_STRIPE_WEBHOOK_SECRET` | Go | Stripe API key and the dashboard webhook endpoint's signing secret. Use matching test or live credentials. |
| `NEXUS_STRIPE_PLUS_PRICE_ID`, `NEXUS_STRIPE_PRO_PRICE_ID` | Go | Distinct recurring Stripe Price IDs. Amount and currency come from the hosted Stripe page. |

## Player sign-in and checkout

- Register a personal Microsoft accounts app as a **Web** application. The redirect URI is exactly `<NEXUS_WEB_ORIGIN>/auth/microsoft/callback`. The Go service requests Xbox sign-in scope, binds OAuth state to the browser's short-lived cookie, and uses S256 PKCE and the server-side client secret. It exchanges the Microsoft token for an Xbox user token, an XSTS token and a Minecraft access token, then reads the Minecraft Java profile. Nexus keeps the Minecraft UUID and name in the session and discards all provider tokens. The Microsoft/Xbox sequence follows [Microsoft's Xbox site sign-in documentation](https://learn.microsoft.com/en-us/gaming/gdk/docs/services/fundamentals/s2s-auth-calls/service-authentication/live-website-authentication).
- New third-party Java game-service integrations may require Mojang approval for their client ID. Check the [Java Edition Game Service API Review process](https://help.minecraft.net/hc/es-es/articles/16254801392141-New-Java-Edition-Game-Service-API-Review-or-Application-Process).
- Run `/link` in the lobby to get a private, six-character code. The control plane checks that the issuing lobby is current and that the proxy reports the player there. Issuance allows one code per player every five minutes and up to 60 requests per lobby per minute. A trusted proxy can also issue codes. Enter the code on the dashboard within five minutes. Redemption atomically consumes it and logs the player UUID and issuing service subject. [Lobby guide](lobby.md#sign-in-to-the-web-dashboard)
- Staff accounts currently use the same link-code flow. Requiring in-game confirmation through the trusted proxy before creating a staff browser session is a follow-up.
- Microsoft login starts and link-code redemptions each have a token bucket per client (burst 12, one token every five seconds). A client is an IPv4 address or an IPv6 /64, because one subscriber usually holds a whole /64. Every IPv6 client in the same /48 also shares a ceiling (burst 36, one token every 1.7 seconds), below the global ceilings, so rotating /64s inside one allocation cannot drain them. Requests with a User-Agent also share a narrower per-client/browser bucket (burst eight, one token every 7.5 seconds). Malformed and expired code attempts use client tokens. The global ceilings are 120 starts and 60 valid-format redemption attempts per minute. PostgreSQL shares the counters across replicas.
- The browser receives a 30-minute Ed25519 JWT with `sub=player:<uuid>`, `role=player`, `iat` and `exp` in an HTTP-only, host-only, SameSite=Lax cookie. In HTTPS the cookie also has Secure and the `__Host-` prefix. Connect mutations use same-origin POSTs. Logout clears the browser cookie. A copied session token expires on its original schedule.
- Configure recurring Plus and Pro prices and enable subscription updates and cancellation in the Stripe customer portal. Existing subscribers use that portal for billing and plan changes. Register an HTTPS **snapshot event** webhook at `/webhooks/stripe` for `checkout.session.completed`, `checkout.session.async_payment_succeeded`, and `customer.subscription.{created,updated,deleted,paused,resumed}`. The handler verifies the raw body signature and reconciles current Stripe subscription state for the bound player and customer. An active or trialing subscription with a configured price grants its plan. If no eligible subscription remains, the Stripe-managed entitlement returns to Free. Checkout redirects display status. The webhook writes the entitlement. See [Stripe Checkout](https://docs.stripe.com/api/checkout/sessions/create) and [webhook signature handling](https://docs.stripe.com/events/manage-webhook-endpoints#signature-errors).

## Store and account

- `/store` links to supporter rank comparison, gem packs, the gallery, bundles, seasonal offers, and the `season-1` Battle Pass. Product pages show the catalog's purchase alternatives, prerequisites, and fixed contents. Cosmetic rarity only labels the collection. Subscription prices show the renewal period. The rank comparison describes Beacon's casual and ranked queue priority and shows the bonus CustomGame slots added to the player's hosting plan. [Queue order and hosting limits](controlplane.md)
- The storefront and account pages request the public catalogue. A signed-in admin or owner can turn on **Show upcoming products** in the store to preview scheduled offers. The browser uses the signed session for wallet, entitlements, inventory, and purchase history. `EquipItem` and `UnequipItem` both return the resulting loadout, which replaces the displayed selection.
- At checkout, `SetCreatorCode` saves any referral change before `CreateEconomyCheckout` creates a Stripe session. Wallet purchases use `PurchaseProduct` and include the catalog entry the buyer reviewed. For gifts, the browser resolves the Minecraft name with `AuthService.ResolveMinecraftPlayer`, then uses `GiftProduct` with the recipient's UUID. The current Stripe checkout accepts self-purchases. Each purchase attempt uses an idempotency key that can be reused on retry.
- Use `/store/checkout?status=complete` and `/store/checkout?status=canceled` as the Stripe return routes. The website also recognizes `/store?checkout=complete` and can identify a return to `/store` in the browser tab that opened checkout. The landing page is informational. After webhook confirmation, the payment appears in `/account/purchases`.
- The Battle Pass reads `ProgressionService.GetBattlePass` and posts claims through `ClaimBattlePassReward`. The product page requires loaded reward details to start a pass purchase.
- The footer links to the terms of sale, refund policy, and privacy notice. Fill in the operator and support details and confirm the policies against actual fulfillment and support practices before publishing. [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines)

## Public pages and revenue

- `/games` summarizes the [game guides](games/). `/leaderboards/:game` queries `GetProgressionLeaderboard` with UTC daily, weekly, monthly, seasonal, or all-time periods. Player links use UUIDs at `/players/:uuid`. The public profile and guild badge come from `GetProgressionProfile` and `GetGuildTags`. Private progression profiles stay out of public results. Public guild details use entries from `GetGuildLeaderboard`.
- The `/admin/revenue` route and navigation entry require stored `owner` or `admin` roles. For live requests, the control plane must authorize the browser session on both `GetGrowthAnalytics` and `GetCreatorPayouts` using the same roles. Never put an operator token in the web build. The reports display daily and per-product revenue by currency, refunds, daily checkout and purchase counts, and creator-attributed gross and payouts.
- The current RPC fields do not provide visits, web sign-ins, active subscriptions, or separate chargeback counts. Demo mode supplies sample values and the live dashboard shows those metrics as unavailable. Anonymous guild standings and pass reward previews depend on the control plane allowing anonymous reads of `GetGuildLeaderboard` and the public tier data in `GetBattlePass`.

## Paused servers and custom domains

- A server tagged `over-quota` shows a **Paused** badge in place of its phase, on My servers and on its settings page, with "Paused: over your plan's limit — upgrade or free a slot" and a link to the plans page. The start button stays, labelled **Try to resume**, because an upgrade or a freed slot clears the pause on the next start. A `failed_precondition` reply for the plan shows the same explanation ([plan changes](controlplane.md#plan-changes)).
- The public directory renders the badge for any server that carries the tag. The browser's public projection keeps the `over-quota` tag and drops every other tag.
- Server settings list the Nexus address and each verified custom domain, then every reserved hostname that does not route yet from `Server.pending_domains`: claims waiting for DNS, challenges against a hostname another server holds, and verified domains paused by the plan. Waiting claims and challenges show their TXT and CNAME records, the time left on the 72-hour lease and a **Renew lease** button. **Get DNS records** calls `AddCustomDomain` and reports the lease and the `challenge` flag from its reply. The page keeps no claims in browser storage, so every device shows the same state.
- `pending_domains` reaches the browser only for the server's owner and its delegated admins. Public listings omit it and keep only the `over-quota` tag. The challenge rule and the plan rule are under **How custom domains are claimed** ([leases](controlplane.md#custom-domain-leases)).
- Members are managed on the same page with the player's session. On a persistent world the owner can also promote a member to admin or remove the grant.

## Staff panel

The **Staff** navigation opens `/staff/players` for helpers and higher network staff. Private staff routes require a same-origin session. The control plane reads the signed-in player's current stored roles on every protected RPC.

| Page | Access |
| --- | --- |
| **Player lookup** at `/staff/players` | Helpers and above can look up a known Minecraft name or UUID, view roles and last login, inspect reports and issue permitted punishments. Moderators and above also see the current proxy-reported backend, punishment history, associated accounts and pending ranked holds for the player. |
| **Reports** at `/staff/reports` | Helpers can list and claim open reports and add private notes to their own claims. Moderators can resolve their own claims. Admins can add notes to and resolve any unresolved report. |
| **Ranked review** at `/staff/ranked` | Admins and owners can review matches they did not play. Clearing applies the rating. Confirming excludes the match from rating and requires outranking every participant. The decision needs a reason. The evidence disclosure shows NexusGuard reports for the flagged player on that server. |
| **Audit log** at `/staff/audit` | Moderators and above can filter moderation, role and tournament staff actions by exact actor, target ID and action. Admins and owners also see hosting-console and ranked-review audits. Each source shows up to the latest 100 matches. |
| **Server overview** at `/staff/servers` | Admins and owners can see fleet status, official realms, and the latest player and server counts from fresh heartbeats. |

Evidence can be a link or a plain reference. Issue, revoke and extend forms require a reason. Temporary durations use whole seconds. Extensions add time to the recorded expiry, and an equal expiry is safe to retry. The player page keeps history and alt lookups at moderator rank and applies the same punishment limits as in game. [Moderation hierarchy](moderation.md#staff-hierarchy)

## Staff administration

Players whose roles grant other roles (`owner`, `admin` or `senior_moderator`) get a **Manage roles** link on the panel and can open the existing `/staff` directory. Direct visits by other players return "Page unavailable". [Network roles](roles.md) lists who may grant what.

- The page lists staff from `PlayerService.ListStaff`, with a filter for each of the eight roles, each member's last login and who last changed their roles.
- **Change roles** and **Add staff** call `SetPlayerRoles` with an optional reason for the audit log. The form offers only the roles the viewer can grant: an owner every role but `owner`, an admin every role below `admin`, a senior moderator `helper`. Saving keeps the member's other roles, which the viewer cannot change. **Add staff** adds to a player's existing roles.
- A row is editable only when the member's staff rank is below the viewer's and the member is not the viewer. Rows above show "Managed by higher-ranked staff". A network operator names the first owner with `nexusctl` ([first owner](roles.md#name-the-first-owner)).

The control plane authorizes these calls for a `player` session against the session's stored roles and the grant matrix. `webauth.BrowserClaims` passes `SetPlayerRolesRequest` and `ListStaffRequest` through for a signed-in player without rewriting them, and rewrites `GetProfileRequest` to the session's own UUID. `src/hosting.ts` keeps the role IDs, names, ranks and grants the page uses, and `src/hosting.test.ts` fails when they drift from `platform/client/src/main/resources/nexus/roles.json`.

## Control-plane wiring

The packages in `services/internal/webauth` and `services/internal/billing` are mountable. The control-plane and lobby owners can wire them up as follows.

1. Opt in when `NEXUS_WEB_ORIGIN` is set. In control-plane startup, load a private Ed25519 key from `NEXUS_WEB_JWT_PRIVATE_KEY_FILE` with the existing `loadSigningKey` helper and pass the control plane's existing public service key separately. For PostgreSQL, construct the challenge store with `webauth.NewPostgresStore(init, pool)` and call its `Prune(ctx, time.Now())` from a periodic worker. Local memory-mode testing can use `webauth.NewMemoryStore()`. The PostgreSQL constructor creates the challenge table and expiry index. Initialize it after the existing migrations.
2. Build `authConfig := webauth.ConfigFromEnv(webSigningKey, servicePublicKey, challengeStore)`. Set `authConfig.ValidateLinkIssuer = service.IsCurrentWebLinkIssuer` and `authConfig.PlayerOnLobby = service.PlayerOnWorkload` so lobby issuance checks the credential and player location. Set `authConfig.Logger` to the control-plane logger for trusted-proxy warnings and link sign-in audit entries. Construct `webAuth, err := webauth.New(authConfig)` to resolve the initial trusted proxy DNS names.
3. Read `stripeConfig, err := billing.StripeConfigFromEnv(authConfig.Origin)`. If enabled, initialize `billing.NewPostgresStore(init, pool, service.WriteBillingPlan)` with the adapter below. Pass that store to `billing.NewStripe(stripeConfig, stripeStore)`. Pass the resulting provider to `billing.NewService(payments)`. With billing disabled, use `billing.NewService(nil)` so the plans page can still query availability.
4. Mount the auth and billing handlers on the top-level API mux and wrap the entire mux, including the existing networking endpoints, so that they can see the same verified browser session.

   ```go
   existing := service.Handler(servicePublicKey, synced.Load)
   mux := http.NewServeMux()
   mux.Handle(webAuth.Handler())
   mux.Handle(webBilling.Handler())
   mux.Handle("/webhooks/stripe", webBilling.Webhook())
   mux.Handle("/", existing)
   httpAPI.Handler = webAuth.Middleware(mux)
   ```

5. With web enabled, add the following branch to the existing control-plane unary interceptor before bearer parsing. Keep the existing logging outer wrapper and service bearer auth after the branch. The helper allows public listings, queues and leaderboards. Player RPCs receive the cookie-derived actor or viewer UUID. Server ownership, start permissions, validation and plan quotas continue to run inside the control-plane methods. Server settings look up the ID in the player's own listing. General `GetServer`, `ResolveHost` and queue mutation stay service-only. The moderation, progression and staff handlers authorize their own staff panel RPCs.

   ```go
   if webEnabled {
       claims, handled, err := webauth.BrowserClaims(ctx, req)
       if handled {
           if err != nil {
               return nil, err
           }
           request, cancel := context.WithTimeout(ctx, 15*time.Second)
           defer cancel()
           response, err := next(context.WithValue(request, identityKey{}, claims), req)
           if err == nil {
               webauth.FilterBrowserResponse(req, response)
           }
           return response, err
       }
   }
   ```

   Browser cookie tokens are verified in `webauth.Middleware`. The existing `platform.VerifyToken` continues to handle service bearer tokens. Public browser listings omit member IDs, server settings and internal pod addresses.

6. The plan writer is implemented by the control plane as `service.WriteBillingPlan` (services/internal/controlplane): it applies a verified provider entitlement in the supplied transaction under the same metadata lock as quota checks, and reconciles entitlements (pausing excess servers with the `over-quota` tag and unrouting excess custom domains; never deleting worlds). See docs/controlplane.md.

## Static deployment

Build with the public join address:

```sh
cd web
pnpm install --frozen-lockfile
pnpm generate
VITE_NEXUS_PLAY_DOMAIN=play.example.test VITE_NEXUS_SITE_URL=https://nexus.example pnpm build
```

### Public HTML and search indexing

Publish the entire `web/dist` directory. The production build renders the guest React tree for each URL. The browser hydrates those same controls and then loads the session and live data through Connect. No control-plane access is needed during the build.

| Routes under each of `/en`, `/es`, `/pt-BR`, `/fr`, and `/de` | Content in the HTML response |
| --- | --- |
| Home, `/games`, `/games/:game`, `/plans` | Landing content, hosting plans and a page for each game in the web catalogue. The home activity counters update in the browser. |
| `/store`, ranks, gems, cosmetics, bundles, seasonal, `/store/battle-pass`, `/store/product/:id` | The configured public product catalogue, prices, fixed contents and pass introduction. Reward tiers, player progress and purchase eligibility load live. |
| `/browse`, `/leaderboards`, `/leaderboards/:game`, `/tournaments`, `/events`, `/guilds`, `/players` | Localized headings, navigation and applicable filters. Server lists, scores, events, guild standings and tournament entries load live. |
| `/players/:uuid`, `/guilds/:id`, `/tournaments/:id`, uncatalogued product IDs | A shared, localized detail shell per route family. It contains no identity or standings and starts with `noindex`. The profile, guild and product views update metadata when public data arrives. |
| `/terms`, `/refunds`, `/privacy` | The reviewed policy in English, with localized navigation, metadata and a language notice. Each wrapper points to the English canonical and advertises the English policy alternate. |

Set `VITE_NEXUS_SITE_URL` to the deployment origin for absolute canonical, alternate and share URLs. The build writes `sitemap.xml` as an index of five files in `sitemaps/` and announces it in `robots.txt`. Sitemaps include the canonical public pages and products available at build time. Private routes and individual live profiles are excluded. Local builds without an origin omit the sitemaps and absolute discovery links. Unprefixed routes retain an English HTML entry point for existing links. A locale prefix selects the language on first paint and on subsequent navigation. Older `?lang=` links are normalized in the browser.

By default, product pages use `services/internal/economy/default.yaml`. For a customized deployment, set `NEXUS_WEB_ECONOMY_CONFIG` to the same economy YAML used by the control plane (relative paths resolve from `web/`). The bundle and prerendered pages include only products available when the build starts. Products released later appear through the live catalogue and receive prerendered pages on the next build. Rebuild when products, prices, or availability windows change. Product names and catalogue descriptions retain their configured wording. Monetary offers use the configured ISO currency and its minor-unit precision. Coins and gems remain in-game prices. Checkout requires the live catalogue.

The home and store heroes preload the bundled WebP and reserve space in CSS. System fonts render immediately. Tiny blocking stylesheets are inlined, and larger stylesheets use cacheable hashed URLs.

On December 2, 2026, headless Chrome 158 measured the production Spanish home page at 1280 × 800 over loopback. Across three loads with the HTTP cache cleared, median first contentful paint and largest contentful paint were both 628 ms (range 104–816 ms). Median cumulative layout shift was 0 (maximum 0.000015). The sample used local empty Connect responses, no CPU or network throttling and a 2.5-second observation window. Field performance and interaction latency require production measurements.

### Host routing

Proxy Connect and webhook requests to the control plane. Serve a generated page before the matching detail shell, then use `spa.html` for remaining app routes. The Vite preview server uses this lookup order locally. For nginx, replace the upstream host with the Helm Service DNS name:

```nginx
server {
  listen 8080;
  root /usr/share/nginx/html;

  location ^~ /nexus.v1. {
    proxy_pass http://nexus-controlplane:8080;
    proxy_http_version 1.1;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
  }

  location = /source {
    proxy_pass http://nexus-controlplane:8080;
  }

  location = /webhooks/stripe {
    proxy_pass http://nexus-controlplane:8080;
  }

  location = /auth/microsoft/callback {
    access_log off;
    add_header Cache-Control "no-store";
    try_files /spa.html =404;
  }

  location /assets/ {
    add_header Cache-Control "public, max-age=31536000, immutable";
    try_files $uri =404;
  }

  location ~ ^(?<family>/(?:en/|es/|pt-BR/|fr/|de/)?(?:players|guilds|tournaments|store/product))/[^/]+/?$ {
    add_header Cache-Control "no-cache";
    try_files $uri/index.html $family/detail.html =404;
  }

  location / {
    add_header Cache-Control "no-cache";
    try_files $uri/index.html $uri /spa.html;
  }
}
```

The footer's **Source code** link follows `GET /source` to the `global.sourceUrl` configured by Helm. If the dashboard is served without the control-plane redirect, build with `VITE_NEXUS_SOURCE_URL` set to the corresponding repository or revision URL.

Keep the Origin and Cookie headers, body and Connect response headers intact. Avoid recording callback query strings in ingress access logs. Rate-limit sign-in and checkout requests at the ingress by client IP to supplement the auth challenge limits. The same static routes can be mounted on the control plane with a file server and the same detail-shell and `spa.html` fallbacks if the Helm deployment serves both from a single container.

### Trusted proxies

The client address behind the sign-in and `/link` rate limits comes from X-Forwarded-For, read right to left only through trusted hops. With the dashboard nginx in front of the control plane and no trusted proxies, every browser looks like the nginx pod and shares one bucket: a single client can then block sign-in and `/link` for everyone.

Trust each hop, and nothing else:

- **Dashboard nginx in the release namespace:** set `auth.web.trustedProxyPodSelector` to the dashboard pod labels, such as `{app.kubernetes.io/name: nexus-dashboard}`. The chart renders a headless Service `<release>-web-proxies` that selects exactly those pods and adds its DNS name to `NEXUS_WEB_TRUSTED_PROXY_CIDRS`.
- **Ingress controller:** add a headless Service that selects only the controller pods (for example `ingress-nginx-proxies.ingress-nginx.svc`) to `auth.web.trustedProxyCIDRs`, or the controller's fixed node or load-balancer CIDR.
- Keep `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;` in the dashboard nginx so each hop appends its peer.

> **Warning:** never trust the whole pod CIDR or node CIDR. Any pod in a trusted range can send a forged X-Forwarded-For and choose its own rate-limit identity, which defeats the per-client limits.

With the client → ingress → nginx → control plane path configured, a client that forges leftmost X-Forwarded-For entries is still bucketed by the address the ingress saw. When X-Forwarded-For arrives from a private peer that is not trusted, the control plane logs a warning at most every 10 minutes and counts `nexus_web_untrusted_forwarded_requests_total{proxies_configured}`. The Helm NOTES also warn when `auth.web.origin` is set without trusted proxies.

## Verification

```sh
make proto
(cd services && go build ./internal/webauth/... ./internal/billing/...)
(cd services && go test -race ./internal/webauth/... ./internal/billing/...)
(cd services && go vet ./internal/webauth/... ./internal/billing/...)
(cd web && pnpm generate && pnpm test && pnpm build && pnpm audit)
```

`pnpm test` uses Node’s test runner for plan pauses, domain leases, the canonical role catalog, storefront pricing, checkout requests, equip actions, revenue role gates, and SEO metadata and sitemap generation. `pnpm generate` regenerates the checked-in web TypeScript descriptors from the proto files listed in `web/buf.gen.yaml`.

Go tests use local HTTP fakes for Microsoft, Xbox, Minecraft Services and Stripe. With a mounted control plane, verify both sign-in paths, private listing isolation, and Stripe test-mode Checkout and webhook entitlement updates before switching to live credentials.

## Landing artwork

The local asset `web/src/assets/nexus-valley.webp` was generated with built-in ImageGen and compressed to WebP for the landing page.

> Use case: stylized-concept. Landing-page hero background for Nexus, a Minecraft Java community hosting platform. Create an original cinematic wide voxel landscape, oblique view of terraced grassy cube cliffs, squared pine treetops, one tiny warmly lit log cabin, a staircase waterfall dropping into an evergreen river valley. Landscape detail concentrated toward the right; left side fades to near-black evergreen fog with generous empty space for white typography overlay. Moody sunset with a restrained mint and green palette, distant layered mountain silhouettes, carefully lit dimensional cube forms. 3:2 landscape crop with main subject in right center. No typography, logos, UI, characters, watermarks or reference to specific existing game artwork.
