# Play and host on Nexus

One Minecraft address gets a player to the network lobby. From there they can join an official queue, gather a party, or create a server that friends reach by name. The dashboard gives hosts another way to manage the same servers. [Lobby guide](lobby.md) · [Dashboard](web.md)

## Official games

| Game | What players do |
| --- | --- |
| [Ultra Hardcore](games/uhc.md) | Gather supplies, survive without natural regeneration and fight through a shrinking border. |
| [UHC Meetup](games/meetup.md) | Start with combat gear and jump into the PvP portion of a UHC match. |
| [Hunger Games](games/hungergames.md) | Search for chest loot and survive the field as combat opens. |
| [SkyWars](games/skywars.md) | Loot an island, bridge into danger and eliminate the remaining teams. The chart includes solo and doubles queues. |
| [FightClub](games/fightclub.md) | Duel opponents in separate pits. Winners take their upgrades to the next round until one champion remains. |

Warm fleets keep joinable games available. The matchmaker looks for enough seats for the full party and confirms each player's arrival. Match results feed game stats and leaderboards.

## Player-hosted worlds and matches

A host can create a survival world, share its dedicated `<slug>.<play-domain>` address and choose public, unlisted or private visibility. Members can enter a private world, and owners can delegate world management to selected members. Plans with custom domains can attach a verified hostname. A public listing, a known hostname and a server's local whitelist each serve different admission or discovery purposes. [Survival controls](survival.md) · [Routes and access](controlplane.md)

With the stock survival template, ten idle minutes trigger sleep. The agent commits a compressed world snapshot and frees the game pod. An eligible ping or player join can bring the world back at the same address. A host can turn off guest wake-on-join. Startup time depends on the world size, available node capacity and image cache.

For a one-session event, the stock **Custom UHC** template creates a 32-slot ephemeral match on Plus or Pro. Its idle timeout is ten minutes and its maximum lifetime is four hours. Additional hostable games depend on the templates a network operator enables. [Shipped templates](../deploy/helm/nexus/values.yaml)

## Hosting plans

These are the seeded control-plane limits. Memory is a ceiling per server. A template chooses its actual allocation and player cap. Custom domains count across the owner's servers and include pending claims. Every plan permits persistent hosting. [Plan seeds](../services/migrations/00001_controlplane.sql) · [Quota and template checks](../services/internal/controlplane/servers.go)

| Plan | Owned servers | Memory per server | Custom domains | Stock player-creatable offerings |
| --- | ---: | ---: | ---: | --- |
| Free | 1 | 2 GiB | 0 | Vanilla Survival |
| Plus | 3 | 4 GiB | 3 | Vanilla Survival, Custom UHC |
| Pro | 10 | 8 GiB | 10 | Vanilla Survival, Custom UHC |

The dashboard supports a private lobby `/link` code and optional Microsoft sign-in. Where billing is enabled, the hosted Stripe page displays the operator's configured price and currency. A verified webhook updates plan entitlement. [Sign-in flow](architecture/sign-in.md) · [Dashboard setup](web.md)

## Operating economics and roadmap

An empty persistent world uses storage while a warm match uses memory to shorten the queue. Operators can budget those separately, fill owned machines first and set limits on cloud overflow. The cost model shows when releasing a world actually avoids a VM-hour. [Worked example](cost-model.md)

Current implementation and test evidence cover the game plugins, hosting controls and infrastructure. Authored maps, cosmetics, anti-cheat integration and replays remain roadmap items. [Roadmap](ROADMAP.md) · [Multiplayer test evidence](testing-e2e.md)
