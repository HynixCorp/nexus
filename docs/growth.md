# Growth and revenue analytics

The control plane mounts [GrowthService](../proto/nexus/v1/growth.proto) when `growth.enabled` is true. The lobby can use the asynchronous [GrowthClient](../platform/client/src/main/java/us/jcedeno/nexus/client/growth/GrowthClient.java). Personal requests use a signed browser session or the trusted lobby or proxy credential. Browser analytics reads require the `owner` or `admin` role on the current profile. Operators can also read analytics and publish announcements with an `admin:<name>` service credential.

## Voting

Enable `growth.votifier.enabled` to expose the control plane's dedicated TCP listener via `<release>-votifier`. It defaults to port 8192 and a LoadBalancer Service. Configure one site per Votifier service name and place its token in a Kubernetes Secret. A v2 site signs the original JSON payload with HMAC-SHA256 and uses the challenge from that connection. [NuVotifier wire decoder](https://github.com/NuVotifier/NuVotifier/blob/9d69da2dab29950158b19463f96662ae7bce52ab/common/src/main/java/com/vexsoftware/votifier/net/protocol/VotifierProtocol2Decoder.java)

```yaml
growth:
  config:
    voteSites:
      - id: example
        service: Example Server List
        displayName: Example Server List
        url: https://example.com/vote
        tokenEnv: NEXUS_VOTE_EXAMPLE
        cooldownMinutes: 1440
        rewardCoins: 25
  votifier:
    enabled: true
    tokens:
      NEXUS_VOTE_EXAMPLE: {name: nexus-vote, key: example-token}
```

For legacy v1, give the list the RSA-2048 public key. Set `growth.votifier.legacySecret` to a Secret with the matching private PEM at `private.pem`, and set the site's `legacyCIDRs` to the list's TCP sender addresses. The LoadBalancer and NodePort Services preserve the TCP source address with `externalTrafficPolicy: Local`. Check that the load balancer also preserves it end to end. RSA is public-key encryption, so the sender allowlist supplies authentication for this legacy protocol. [NuVotifier legacy decoder](https://github.com/NuVotifier/NuVotifier/blob/9d69da2dab29950158b19463f96662ae7bce52ab/common/src/main/java/com/vexsoftware/votifier/net/protocol/VotifierProtocol1Decoder.java)

Vote timestamps must be Unix seconds or milliseconds within the configured age window. A site may send a signed UUID with v2. A vote with only a player name resolves to the most recently seen matching Nexus profile, so that player must have joined the network first. Retries of an accepted vote return success without another reward. A second vote during the configured per-site cooldown has no effect. The streak counts consecutive UTC days with an accepted vote from any site. When the party threshold is reached, every distinct voter in that round gets the configured coin bonus and online players see the party announcement. The next round starts at zero. An eligible online player can receive one targeted reminder per UTC day.

Each Votifier replica accepts up to 64 simultaneous connections and up to four from one source IP. Send the first two bytes of the vote within two seconds of connecting.

For external NATS, grant the control plane publish on `nexus.growth.vote`, `nexus.growth.party`, `nexus.growth.reminder`, `nexus.player.message` and `nexus.broadcast`. Consumers that need growth event payloads subscribe to the specific growth subjects. Normal in-game reminder and party text uses the existing proxy message and broadcast subjects. Votifier receipt, wallet delivery, and event publication have separate retry semantics. Clients can deduplicate growth events by their ID.

## Daily rewards and referrals

`GetDailyReward` returns the current UTC date and the fixed escalating coin calendar. Pass that date to `ClaimDailyReward` on initial submission and retries. The final reward tier repeats for longer streaks. An active supporter can bridge one skipped UTC day per streak and advances by one tier when they claim again. The bonus uses the current economy supporter entitlement. A claim first commits a durable receipt and an economy grant; `reward_pending` indicates that wallet delivery is still in progress.

Share the permanent invite code from `GetReferralCode`. A new player applies the code with `RedeemReferralCode` before reaching the configured `games_played` milestone. The default referrer must have joined Nexus at least seven days earlier, and the referee's first network login must be within two days. Growth uses first Nexus login for account age. Both accounts must have a recent moderation IP observation, and their observed digests must differ across the lookback window. The milestone worker checks the digests again at payout. A referrer can earn for up to five new accounts per UTC month and 30 overall by default. Each referee has at most one referrer. Pending referrals expire after 30 days. Referral rewards go to both wallets through separate idempotent economy grants.

Production referrals require PostgreSQL and moderation IP observations from the proxy. Growth counts one verified match per participating player from the control-plane ledger. Referral qualification starts with matches admitted through the verified stream and works independently of progression. Set `referralGames: 0` to disable the referral program.

## Discord

Enable `growth.discord.linking` with web authentication enabled and set `growth.discord.clientId` to the OAuth application's ID as a quoted string. Standalone control planes set `discordClientId` in `NEXUS_GROWTH_CONFIG`. Your OAuth page or bot-assisted sign-in requests the `identify` scope and passes the user's access token with the current in-game `/link` code to `LinkDiscord`. Growth checks the application and user with Discord before consuming the five-minute Minecraft code. Each Minecraft and Discord account can participate in a single link. [Discord authorization information](https://docs.discord.com/developers/topics/oauth2#get-current-authorization-information)

Each replica limits linking to 12 requests per UTC minute per client IP bucket and six per verified Discord account. Client IPs use the web authentication trusted-proxy configuration. IPv6 addresses share a bucket per /64.

Configure `growth.discord.webhookSecret` with an HTTPS Discord webhook URL at `webhook-url`. Purchase shout-outs start disabled and require explicit player consent through `SetPurchaseShoutouts`. Shout-outs omit the payment amount and suppress mention notifications. The webhook can also publish tournament or match highlights and new-season announcements submitted by an operator.

```sh
nexusctl growth announce -kind highlight -key finals-dec -title "Winter finals" \
  -description "SkyWars finals start at 20:00 UTC."
nexusctl growth announce -kind season -key winter-start -title "Winter season" \
  -description "The winter battle pass is available."
```

Optional role sync uses a Secret set through `growth.discord.botSecret`, with the token at `bot-token`. Set the Discord guild ID and map supporter rank IDs to Discord role IDs in `growth.discord.roles`. Reserve those roles for the bot and give it Manage Roles with its highest role above the managed roles. Linked accounts are reconciled after linking or unlinking and on a ten-minute interval to account for entitlement changes or expiration. [Discord guild member roles](https://docs.discord.com/developers/resources/guild#add-guild-member-role)

## Analytics

```sh
nexusctl growth analytics -from 2026-11-01 -until 2026-12-01 -o json
```

The period uses an inclusive start and exclusive end in UTC and accepts up to 93 days. Presence comes from Velocity's authenticated JetStream KV writes. Sessions with no logout close at the last observed heartbeat. Top games sum observed time on game backends in the requested days, with intervals divided at UTC midnight. After a presence outage, KV can recover current locations. Transitions that began and ended entirely during the outage may be missing.

The PostgreSQL projections include distinct active players for each day and the trailing 7 and 30 calendar days. D1, D7 and D30 measure how many of a first-observed cohort were present exactly that many days later. Cohort retention appears after the measured day has closed. The funnel reports daily distinct game joiners, checkout starters and paying players alongside DAU. A payer can appear on a day without a checkout if the purchase renews a subscription or settles later. Revenue groups confirmed gross, refunds and ARPDAU by UTC day, currency and product. Funds in different currencies and virtual currency purchases are excluded from a currency's real-money totals. Refunds are assigned to the UTC day when recorded. Data capture starts when growth is enabled.

Goose tracks the PostgreSQL schema in `goose_growth_version`. The growth outbox receives purchase, refund and successful checkout creation events in the originating PostgreSQL transaction. Its worker updates idempotent rollups and delivers growth NATS events and Discord announcements. Discord can receive a duplicate message if the destination accepted it and the control plane lost the delivery acknowledgment. Economy grants remain idempotent via their stable keys.

Use the chart's `monitoring.enabled` and `monitoring.dashboard` to load the Nexus Growth Grafana dashboard. Prometheus receives aggregate active player windows, daily counters, currency totals and delivery outcomes. Metrics labels contain no personal data.

### Retention and player data deletion

Growth stores recent daily activity, game-join, checkout and payer flags, vote and referral counts, and session counts by player UUID. Set `growth.config.analyticsRetentionDays` in Helm or `analyticsRetentionDays` in `NEXUS_GROWTH_CONFIG`. The default is 120 UTC days and the allowed range is 60–3,660. The leader purges rows, event deduplication keys, and daily reward receipts older than the cutoff at startup and then hourly. It saves mature aggregate activity, funnel and cohort statistics before removing their source rows. Historical revenue and game playtime totals are stored as aggregates. After a player has been absent for the full retention window, a return can count as a new first observation.

```sh
nexusctl growth delete-player-data -confirm PLAYER_UUID
```

`DeleteGrowthPlayerData` requires an operator bearer credential and can be retried for the same UUID. It removes the player's growth activity, current presence, daily rewards, voting history, referral code and relationships as referrer or referee, Discord link and consent, and queued personal growth deliveries. Linked roles are queued for removal when Discord role sync is enabled. Historical aggregate reports and economy transactions remain available. New network activity can create new growth records for the same UUID.

For isolated development, the memory store supports daily rewards, voting and presence analytics and loses data on restart. Use PostgreSQL for end-to-end revenue capture and verified referrals. Run focused tests with `go test ./internal/growth ./internal/nexusctl` from `services/`, and provide `NEXUS_TEST_POSTGRES_URL` to exercise the PostgreSQL variants.
