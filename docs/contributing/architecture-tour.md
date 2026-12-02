# Follow a player through Nexus

Start at the [component map](../../ARCHITECTURE.md#component-map). Velocity owns the Minecraft connection. A Paper process owns the world a player sees. NexusCore gives its plugins identity, messages and access to the local agent.

```mermaid
flowchart LR
  Client --> Velocity --> Lobby
  Lobby -->|queue request| CP[Control plane]
  CP -->|assignment| Bus[NATS]
  Bus --> Velocity
  Velocity -->|transfer| Game[Game on Paper]
  Game -->|heartbeat and result| Agent
  Agent -->|authenticated result| CP
  CP --> DB[(PostgreSQL)]
```

1. **Join.** Read [routing and wake](../../ARCHITECTURE.md#routing-and-wake). Follow a hostname from the edge to an eligible backend. Look at the [Velocity registry](../../proxy/velocity/src/main/java/us/jcedeno/nexus/proxy/ServerRegistry.java) to see how it reconciles server registrations.
2. **Play.** Read [matchmaking and results](../../ARCHITECTURE.md#matchmaking-and-results). A Ready pod can host a match that has already started. The queue needs both infrastructure readiness and open seats. Trace a round through [GameSession](../../platform/game-api/src/main/java/us/jcedeno/nexus/game/GameSession.java) from join to elimination, result submission and recycle.
3. **Replace or restore.** Read [server lifetimes](../../ARCHITECTURE.md#server-kinds-and-lifetimes) and the [snapshot retirement sequence](../../ARCHITECTURE.md#snapshot-retirement). A fleet can replace an empty game. A persistent world needs a committed object-storage receipt before the operator can retire its pod.
4. **Choose the boundary for your change.** Game rules belong in the game module. Check [API and data contracts](../../ARCHITECTURE.md#api-and-data-contracts) before changing messages or storage, and [identity and trust](../../ARCHITECTURE.md#identity-and-trust) before adding a caller. Find the owning module in the [ownership table](../../ARCHITECTURE.md#module-ownership).

```mermaid
flowchart LR
  Template --> Fleet
  Fleet -->|desired replicas| Operator
  Operator -->|start pod| Agent
  Agent -->|supervise JVM| Paper
  Agent -->|commit snapshot| S3[(Object storage)]
  Operator -->|verify before retirement| S3
```
