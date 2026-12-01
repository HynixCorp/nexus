# Dashboard sign-in

```mermaid
sequenceDiagram
    actor U as Player
    participant L as Lobby
    participant W as Browser
    participant A as AuthService
    participant ID as Microsoft, Xbox and Minecraft
    alt Minecraft link code
        U->>L: /link on authenticated connection
        L->>A: CreateLinkCode with player and lobby credential
        A-->>L: Six-character expiring code
        L-->>U: Private code
        U->>W: Enter code
        W->>A: RedeemLinkCode
        A->>A: Atomically consume challenge
    else Microsoft enabled
        W->>A: BeginMicrosoftLogin
        A-->>W: Authorization URL and state cookie
        W->>ID: Authorize sign-in
        ID-->>W: Callback with code and state
        W->>A: CompleteMicrosoftLogin
        A->>ID: Verify flow with PKCE, exchange tokens, read Java profile
    end
    A-->>W: HttpOnly session cookie bound to player UUID
    W->>A: GetSession or authorized same-origin request
```

The control plane keeps the web signing key separate from service credentials. The lobby never sends its bearer token to the browser.
