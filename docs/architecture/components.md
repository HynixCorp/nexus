# Component map

```mermaid
flowchart LR
    MC[Minecraft client] --> V[Velocity]
    V -->|modern forwarding| P[Paper and NexusCore]
    V --> C[Control plane]
    WEB[Web dashboard] -->|same-origin Connect| C
    CLI[nexusctl] --> C
    P -->|loopback Connect| A[Pod agent]
    P -->|scoped API from lobby or survival| C
    V <--> N[NATS and JetStream KV]
    A --> N
    C <--> N
    C <--> DB[(PostgreSQL)]
    C --> K[Kubernetes API]
    K <--> O[Operator]
    O -->|creates pods| A
    A <--> S[(S3-compatible storage)]
    O -->|reads final manifest| S
    K <--> B[Autoscaler]
    B --> VM[Vultr or Linode workers]
```

The CR records desired and observed state. Player traffic goes directly from the proxy to a backend. PostgreSQL keeps ownership and routing metadata, while object storage holds the world itself.
