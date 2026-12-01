# Deployment topology

```mermaid
flowchart TB
    DNS[Base and wildcard DNS] --> E[TCP edge on port 25565]
    E --> V[Velocity replicas]
    subgraph cluster[k3s over private overlay]
       V
       K[Kubernetes API]
       CP[Control plane]
       O[Operator]
       AS[Optional autoscaler]
       D[Dedicated workers]
       B[Burst workers]
       CP --> K
       O <--> K
       AS <--> K
       K -->|schedule game pods| D
       K -->|schedule overflow| B
       V --> D
       V --> B
    end
    AS -->|bounded purchases| Clouds[Vultr or Linode]
    Clouds -->|cloud-init and k3s agent join| B
    D & B <--> S[(World snapshots and template objects)]
    CP <--> State[(PostgreSQL and JetStream)]
```

Placement prefers dedicated capacity. Region, named pool, taints and resource requests can restrict fit. Static pools inventory existing machines. Cloud pools can start at zero and retire empty workers.
