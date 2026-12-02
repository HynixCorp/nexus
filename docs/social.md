# Friends, messages, parties and guilds

Social commands work across Velocity proxies. Friends, privacy settings, guilds and DM evidence use the social PostgreSQL schema. Parties and queue tickets use the existing control-plane records, so Velocity, the lobby and the dashboard see the same roster. The development memory store loses its state when the control plane restarts.

## Commands

| Feature | Commands |
| --- | --- |
| Friends | `/friend add <player>`, `accept`, `deny`, `remove`, `list`, `requests`, `join <player>` |
| Privacy | `/friend settings requests everyone\|nobody`, `messages everyone\|friends\|nobody`, `notifications on\|off` |
| Blocking | `/ignore <player>`, `/ignore list`, `/ignore remove <player>` |
| Direct messages | `/msg <player> <message>`, `/r <message>` |
| Parties | `/party create`, `invite <player>`, `accept\|deny <party-id-or-leader>`, `list`, `kick\|promote <player>`, `leave`, `disband`, `chat <message>`, `warp`, `queue <game> <mode> [region]` |
| Guilds | `/guild create <tag> <name>`, `list`, `top`, `invite <player>`, `accept\|deny <guild-id>`, `join <name-or-tag>`, `requests`, `approve\|decline <player>`, `kick\|promote\|demote\|transfer <player>`, `leave`, `disband`, `motd [text]`, `chat <message>` |

Commands accept player UUIDs and known Minecraft names. Availability uses the same `nexus_players` records Velocity updates when players switch servers. Friends can see one another online. A location appears when the viewer can access that server. Joining needs a ready backend with space. Invite buttons on live notifications and pending request lists run the same commands shown above.

Blocking removes an existing friendship and its pending requests. It prevents private messages and new social invitations between the two players. Party and guild chat filter blocked pairs. The default settings accept friend requests and private messages from everyone and send friend join and leave notifications. Both players’ private-message settings apply when a conversation starts or continues.

Private messages use the moderation store’s active mutes, including a mute scoped to the sender’s current backend. Sending also consumes the same rate budget as party or guild chat. The **Evidence** button copies the `social:dm:<uuid>` reference. Include it in the report details when reporting a DM. Direct moderator and operator service credentials can resolve it through `GetSocialEvidence`. Reads record the staff identity and reference in control-plane logs. The stored message body expires after the configured retention window.

Party invitations expire in five minutes by default. The leader can promote a member or disband the party. A leader who leaves disbands it. When the leader changes backends, followers can transfer if the destination is accessible and has room. During an active match assignment, matchmaking handles the transfers. `/party queue` builds a leader-first roster and calls the existing ticket service. It requires every member to be connected. Roster and leadership changes cancel waiting tickets. An in-progress assignment holds the roster until arrival or reservation expiry.

The guild master manages roles, transfers ownership and disbands the guild. Officers handle invitations, join requests, the MOTD and member removals. Members can use guild chat and leave. The master must transfer ownership or disband before leaving. Guild names and tags are case-insensitive and unique across both namespaces. Names allow 3–24 ASCII letters, digits, spaces and hyphens. Tags allow 2–5 letters or digits. Names and tags are checked against the configured reserved words and profanity terms after case-folding and removal of punctuation and spaces.

## Config and integration

- Helm uses the `social` block in `deploy/helm/nexus/values.yaml`. Outside Helm, set `NEXUS_SOCIAL_CONFIG` to the same YAML or JSON mapping. Durations use Go duration strings such as `5m` or `336h`. Populate `profanity` with the installation’s filter terms.
- The chart sets a party limit of 8 and supporter limits of 12 for Lantern and 16 for Beacon. The limit uses the leader’s active economy entitlement at invite or acceptance time. Expiration leaves current members in place and the normal limit then applies to further admissions.
- Guild XP defaults to 10 per participating member and 5 additional XP per winning member, with one level per 500 XP starting at level 1. The guild XP consumer uses verified match participants and winners from `NEXUS_VERIFIED_MATCH_RESULTS`. It requires two distinct participants and a 30-second round by default. Set `guildXPMinimumSeconds` to change the duration. The durable consumer deduplicates by server and result ID. XP and its result receipt commit together. A pending result uses the current membership if it began by the reported result time.
- The protobuf API lives in [social.proto](../proto/nexus/v1/social.proto). The Java [SocialClient](../platform/client/src/main/java/us/jcedeno/nexus/client/social/SocialClient.java) exposes async methods for all player-facing RPCs. Browser calls get the actor from the verified same-origin web session. Proxies and lobbies supply a connected actor UUID. Lobby calls validate the workload token and the player’s current backend.
- Velocity subscribes to `nexus.social.event` using the proxy broker role. The control plane publishes events from the durable outboxes. Clients treat invite buttons and roster screens as views of authoritative RPC state. Live delivery can be missed across a broker outage. Invitations remain queryable until they expire.
- Velocity uses the guild tag on guild chat. Paper’s chat and tab-list prefix renderers can use `GetGuildTags` in a follow-up. That integration needs authorization scoped to the Paper backend’s players, asynchronous refresh on join and guild membership changes, and composition with the existing role and team display names.

## Verification

Run the store contracts with `cd services && go test ./internal/social ./internal/controlplane -run 'TestSocial(StoreContracts|PartySharesRosterAndMatchmaking)'`. Set `NEXUS_TEST_POSTGRES_URL` to use a disposable PostgreSQL instance as well. Test the proxy command routing with `./gradlew :proxy:velocity:test`. The real-client fixture is `python3 tools/bots/local.py social` and runs two bots through Velocity, a control plane in development mode, and JetStream.
