# Bedrock crossplay

Nexus runs Geyser and Floodgate on Velocity for players using mobile, console and Windows Bedrock. Helm leaves crossplay disabled by default. Java players use the existing Java listener and Mojang authentication. The Velocity image pins Geyser 2.12.1 build 1317 and Floodgate 2.2.5 build 141, both for Java protocol 26.3. The image build checks both SHA-256 digests. [Artifact pins](../deploy/docker/velocity/download-bedrock.sh) · [Third-party notices](../deploy/docker/velocity/THIRD-PARTY-NOTICES.txt) · [Geyser releases](https://geysermc.org/download/)

## Deploy

1. Create the Floodgate Secret in the release namespace. The pinned Floodgate release expects 16 raw AES key bytes even though its key file is called `key.pem`. Use the same Secret for all replicas and roll all proxies after rotating it.

   ```sh
   (
     umask 077
     key_file=$(mktemp)
     trap 'rm -f "$key_file"' EXIT
     openssl rand -out "$key_file" 16
     kubectl -n nexus create secret generic nexus-floodgate --from-file="key.pem=$key_file"
   )
   ```

2. Set the Helm values. Keep `proxy.onlineMode: true`. The entrypoint validates the key and writes the configuration on each start. Keep the Floodgate key restricted to the proxy workload.

   ```yaml
   bedrock:
     enabled: true
     port: 19132
     usernamePrefix: "."
     existingSecret: nexus-floodgate
     advertiseAddresses: "bedrock.example.com:19132"
   ```

3. Publish **TCP and UDP 19132** at the Bedrock endpoint. This Geyser build uses NetherNet. TCP handles signaling, and UDP carries gameplay. For a LoadBalancer, direct Bedrock DNS at the separate `<release>-proxy-bedrock` Service. With `proxy.hostPort: true`, use a public address of a proxy node. Forward the advertised UDP port and preserve client source addresses so IP-digest moderation works. The Bedrock Service uses local external traffic and client-IP affinity. With several replicas, verify the load balancer sends signaling and UDP for the same client to the same ready proxy. A proxy-specific address is an alternative when a balancer cannot guarantee that pairing. The built-in signaling listener uses HTTP and may prompt players to trust it on first connection. For public HTTPS signaling, follow Geyser's reverse-proxy guide. [Port forwarding](https://geysermc.org/wiki/geyser/port-forwarding/) · [HTTPS signaling](https://geysermc.org/wiki/geyser/nethernet-https/)

4. In Bedrock on mobile or Windows, add the Bedrock address and port from **Play → Servers → Add Server**. Consoles that hide the custom-server option need a supported console connection method, such as a compatible LAN relay. Verify each method with the pinned NetherNet transport before publishing it to players. [Console connection](https://geysermc.org/wiki/geyser/using-geyser-with-consoles/)

Floodgate runs only on Velocity. It verifies the Xbox login and chooses the UUID and account name. Paper continues to use the separate Velocity modern forwarding Secret and private ingress. NexusCore receives the authenticated edition through `nexus:bedrock`. Velocity consumes client-originated packets on that channel and only accepts form requests from the player's current backend. The key and the Floodgate plugin stay on the proxy. [Nexus forwarding](proxy.md#install-and-run) · [Floodgate API](https://geysermc.org/wiki/floodgate/api/)

## Identity and account linking

Unlinked sessions use Floodgate's XUID-derived UUID and a prefixed name. The supported prefixes are `.`, `+`, `~` and `!`. Profile, roles, moderation, wallet, purchases, ownership and progression follow the UUID, so changing a display prefix does not create a new account. Use the exact prefixed name or UUID when targeting an unlinked player. Lobby lookups can resolve prefixed names from its online and local profile caches. For a player who has never joined that Paper server, use services that know their network UUID.

A player with both editions can use **Floodgate Global Linking**. Join `link.geysermc.org` on both accounts (Java TCP 25565, Bedrock port 19132). Run `/linkaccount` on one account and enter the returned code with `/linkaccount <code>` on the other. Reconnect to Nexus from Bedrock. Floodgate then presents the linked Java UUID and username, and both editions use the same Nexus account and Paper player data. The proxy still identifies the Bedrock connection for forms and queue rules, and checks active bans against both the Java UUID and original Floodgate UUID for linked Bedrock connections. Nexus has no automatic migration of balances, inventory, roles or progression earned under a separate unlinked UUID. Link before earning rewards or making purchases if both editions should use the same account. Unlinking at the Global Linking server changes which UUID a future Bedrock login uses. [Floodgate Global Linking](https://geysermc.org/wiki/floodgate/linking/)

The lobby's `/link` command signs the current Minecraft identity into the Nexus dashboard. It works for unlinked and linked Bedrock sessions. Microsoft dashboard sign-in still requires a Java profile. To find a Bedrock-only account by name in social commands, use its prefixed name. [Dashboard sign-in](architecture/sign-in.md)

## Forms and gameplay

Bedrock players get forms for selecting games and modes, confirming in-game purchases, browsing and equipping wardrobe cosmetics, accepting party invitations and claiming lobby quests. Each action uses the same authorization and server-side handler as Java. Chest menus remain the fallback for menu actions if forms are unavailable. Java store confirmation uses the existing Paper dialog. Bedrock clients see a small compatible particle effect where a cosmetic uses specialized particles. Display-model previews may report that the visual is unavailable. The cosmetic stays equipped and Java viewers can see its display model.

- **Start with casual play.** Lobby and Survival use the same world and controls through Geyser. Build Battle, TNT Run, Races and casual arcade modes are suitable first tests. Test any Java dialog, offhand interaction or resource pack in a mode before advertising full Bedrock support.
- **Test PvP by input type.** UHC, Meetup, Hunger Games, SkyWars, Bed Wars, Bridge, FightClub and Duels use server-side Java combat rules. Touch and controllers have different aiming, movement, inventory and offhand controls from keyboard and mouse. Mixed queues give all players the same server rules without promising input parity.
- **Configure eligibility.** Templates accept `spec.defaultSettings["bedrock.allowed"]` and fleets can override it in `spec.settings["bedrock.allowed"]`. Use the string `"true"` for mixed play or `"false"` for Java-only. With no explicit value, ordinary play allows Bedrock and queue modes named `ranked` or ending in `-ranked` are Java-only. Every party member must be eligible. The proxy also checks managed backend admission for direct transfers. Apply template and fleet changes to existing backends before advertising a policy change.

## Manual release checklist

1. Install with Bedrock disabled. Verify that Java can join, open the lobby selector and transfer. Confirm neither the Bedrock Service nor Floodgate Secret mount exists.
2. Enable Bedrock. Check the rendered TCP and UDP Service ports, shared key mount and proxy startup logs. Add the address from current Windows Bedrock, a phone and each supported console connection method. Repeat from outside the cluster and through each replica. Confirm source IPs are attributed consistently and check that the Java listener still works.
3. Sign in as a new Xbox-only account. Record its prefixed name and UUID, transfer to another Paper backend and reconnect through a different proxy. Verify roles refresh, wallet, progression and equipped cosmetics still follow that UUID. Use `/link` to sign in to the dashboard and check the same wallet.
4. Open the game selector, choose a game and mode, accept a party invite from Java, buy a low-cost test product, equip it in the wardrobe, and claim a completed quest. Cancel each prompt once and check the corresponding action has no effect. Verify a repeated confirm cannot double-charge or double-claim. Change backends with a prompt open and verify its old response cannot submit.
5. Join a casual queue with a mixed party. Try a ranked queue and a direct transfer to a Java-only backend. Then enable the ranked fleet override, roll the game backends and repeat.
6. Ban a test account by unlinked UUID, then link the two editions and confirm the ban still applies when connecting from Bedrock. Independently test an IP-digest ban. After clearing the test bans, verify that linked Java and Bedrock logins use the Java profile while only Bedrock sees native forms. Check unlinking restores the original Floodgate UUID.
7. Verify cosmetic particles render, display-only previews report their availability clearly and Java spectators still see the full effect.

Run the chart regression with `sh deploy/helm/nexus/tests/bedrock.sh`. The headless `proxy` and `lobby` scenarios cover Java regression only. They use Java protocol clients.
