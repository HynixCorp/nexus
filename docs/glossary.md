# Nexus glossary

| Term | Meaning in Nexus |
| --- | --- |
| Agent | The Go process that starts Paper, serves its loopback API, reports live state and saves/restores the world. |
| Assignment | An instruction for the proxy holding a player to move them to a server. A party's ticket completes when fresh location records show the whole party there. |
| Backend | A Paper server reached through Velocity. Its internal pod address may change while its server ID stays the same. |
| Buffer | The number of joinable instances a ServerFleet tries to keep available. Fleet demand adds to that target up to the replica cap. |
| Burst | Cloud workers added when existing capacity cannot place game pods. A NodePool defines their placement, price and limits. |
| Control plane | Nexus's Go service for routes, server operations, players, queues, plans and other APIs. The Kubernetes control plane separately schedules and manages cluster resources. |
| Dedicated hostname | A hosted server's stable `<slug>.<play-domain>` route. A custom domain is an additional verified name. |
| Dedicated node | An owned or rented always-on machine supplying baseline compute. |
| Desired state / phase | A request such as Hibernated / the operator's observation of how far the server has progressed. A successful stop RPC can return well before retirement finishes. |
| Drain | Close new admissions and advertise zero open slots while preparing to retire a server. A fleet surplus drain also waits for an acknowledgment that no players remain. |
| Ephemeral | A server whose run ends without retaining a world snapshot. Lobbies, official matches, custom games and limbo use this policy. |
| Game state | The match's own stage (waiting, countdown, in game or ending), reported separately from infrastructure readiness. |
| Guest wake | An authenticated visitor starts an accessible sleeping world via its hostname or a join action. The host's guest join policy and the server's cooldown apply. |
| Heartbeat | A periodic report from Paper through its agent with roster, open slots, game state and tick metrics. |
| Hibernation | Stop a persistent world, commit its save to object storage and release its pod. The world keeps its identity and routing metadata. |
| JetStream KV | Expiring key/value state on NATS. Server heartbeats describe available capacity, and proxy-owned player locations confirm transfers. |
| Limbo | An optional lightweight waiting backend that Velocity can use when dynamic lobbies are unavailable. |
| Link code | Short-lived private code issued for a connected Minecraft player and redeemed once for a web session. |
| Manifest / receipt | `latest.json` points to a verified archive. Its receipt identifies the pod, retirement attempt and save kind so the operator can decide when to remove the pod. |
| MinecraftServer | Kubernetes custom resource for a single server's identity, desired runtime and observed status. |
| Modern forwarding | Velocity authenticates the connection and forwards player identity to Paper using a shared forwarding secret. |
| NexusCore | Shared Paper plugin providing identity, UI, language, scheduling and the heartbeat bridge. |
| NodePool | Cluster-scoped resource for a named set of static or cloud workers, including scheduling labels and cloud budgets. |
| Operator | The Nexus Kubernetes controllers that reconcile templates, fleets and individual game servers. |
| Persistent | A long-lived world whose process and pod can stop between visits. Its saved state lives in object storage. |
| Plan | A hosting entitlement controlling server count, per-server RAM ceiling and custom-domain allowance. |
| Retirement ID | Unique ID for one attempt to retire a pod. A later attempt receives a new ID even if the server name stays the same. |
| ServerFleet | Controller-managed group of ephemeral servers with warm capacity, scale-down delay and replica bounds. |
| ServerTemplate | A blueprint for a server kind, game, plugins, resources, settings and lifecycle. Only eligible player-creatable templates appear for hosting. |
| Session ID | Identity of one proxy login. With its start timestamp and conditional writes, it prevents an old disconnect from removing a newer location. |
| Soft capacity | Lobby occupancy threshold used for routing and fleet sizing. A lobby can stop receiving new arrivals before reaching its Paper player limit. |
| Ticket / reservation | The queued request for a roster / a temporary seat hold at a chosen destination pending arrival. |
| Visibility | Public worlds appear in discovery, unlisted worlds can be reached by name, and private access requires ownership or membership. World-level admission rules can apply as well. |

[Architecture contract](../ARCHITECTURE.md) · [Documentation index](README.md)
