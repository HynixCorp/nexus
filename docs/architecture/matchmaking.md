# Matchmaking and arrival confirmation

```mermaid
sequenceDiagram
    participant L as Lobby or proxy
    participant M as Matchmaker
    participant K as JetStream KV
    participant F as Fleet controller
    participant V as Owning proxy
    L->>M: Enqueue leader and party
    K-->>M: Fresh server heartbeats
    alt No server fits roster
        M->>F: Set demand on fleet
        F->>F: Create members up to maxReplicas
    else Joinable destination
        M->>M: Reserve party seats and retain ticket
        M-->>V: Publish nexus.player.assign
        V->>M: GetServer and check readiness and player access
        V->>V: Transfer locally connected players
        V->>K: Conditional location write on backend switch
        K-->>M: PlayerLocation per member
        alt Every member on target
            M->>M: Complete ticket
        else Arrival outstanding
            M-->>V: Retry missing members until reservation deadline
            M->>M: Requeue unexpired ticket on timeout
        end
    end
```

An assignment is a request to move. Only a fresh player location at the selected backend confirms arrival.
