# Persistent world retirement and wake

```mermaid
sequenceDiagram
    participant V as Velocity
    participant C as Control plane
    participant O as Operator
    participant A as Pod agent
    participant P as Paper
    participant S as Object storage
    C->>O: Desired Hibernated via CR (or operator idle decision)
    O->>A: CR drain-requested and new retirement-id
    A-->>P: Heartbeat response requests drain
    P-->>A: Admission closed, gate state in heartbeat
    O->>A: After drain interval, save-request matches retirement-id
    A->>P: Flush and stop JVM
    A->>S: Upload archive, then commit latest.json
    O->>S: Read receipt for pinned pod UID and retirement ID
    alt Matching final or restore-unchanged
        O->>A: Delete pod using UID and resource version
        O->>S: Confirm again after removal
        O->>O: Record snapshot and Hibernated if still desired
    else Missing or mismatched
        O->>O: Retain pod and retry, report Failed if already lost
    end
    V->>C: ResolveHost on eligible ping or authenticated join
    C->>O: Desired Running via CR
    O->>A: Create replacement pod
    A->>S: Fetch manifest and archive, verify size and checksum
    A->>P: Launch Paper
    P-->>A: Fresh heartbeat
    O-->>C: Ready via CR status
    C-->>V: Lifecycle update
    V->>P: Transfer waiting player
```

A matching receipt survives a lost annotation or controller restart. Fleet scale-down has a separate empty-server drain acknowledgment. See the [lifecycle contract](../../ARCHITECTURE.md#snapshot-retirement).
