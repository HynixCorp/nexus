{{- define "nexus.natsConfig" -}}
{{- $perServer := .Values.nats.perServer -}}
{{- $moderation := eq (include "nexus.officialModeration" .) "true" -}}
port: 4222
http_port: 8222

jetstream {
  store_dir: "/data"
}

{{- if $perServer.enabled }}
system_account: NEXUS_SYS
accounts {
  NEXUS_SYS {
    users: [
      { user: nexus-revoker, password: $NATS_CONTROLPLANE_PASSWORD, permissions: {
        publish: { allow: ["$SYS.REQ.SERVER.PING.CONNZ", "$SYS.REQ.SERVER.*.CONNZ", "$SYS.REQ.SERVER.*.KICK"] },
        subscribe: { allow: ["_INBOX.>"] }
      } }
    ]
  }
}
{{- end }}

# The server substitutes its Secret-backed environment variables at startup.
authorization {
  {{- if $perServer.enabled }}
  # Logins other than auth_users are authorized by the control plane, which
  # grants each nexus-server-<id> login subjects for that server only.
  timeout: {{ $perServer.timeoutSeconds }}s
  auth_callout {
    issuer: {{ required "nats.perServer.issuer is required with bundled per-server NATS credentials" $perServer.issuer | quote }}
    xkey: {{ required "nats.perServer.xkey is required with bundled per-server NATS credentials" $perServer.xkey | quote }}
    auth_users: [controlplane, proxy, nexus-revoker]
  }
  {{- end }}
  users: [
    { user: controlplane, password: $NATS_CONTROLPLANE_PASSWORD,
      permissions: {
        publish: { allow: ["nexus.>", "$JS.API.>", "$JS.FC.>", "$JS.ACK.>", "$KV.nexus_servers.>", "$KV.nexus_players.>"{{ if $perServer.enabled }}, "$SYS._INBOX.>"{{ end }}] },
        subscribe: { allow: ["nexus.>", "_INBOX.>"{{ if $perServer.enabled }}, "$SYS.REQ.USER.AUTH"{{ end }}] }
      }
    },
    { user: proxy, password: $NATS_PROXY_PASSWORD,
      permissions: {
        # Velocity's staff commands and party warp use these broker writes.
        publish: { allow: [
          "nexus.player.assign", "nexus.broadcast", "nexus.party.*", "nexus.moderation.staff-chat",
          "$JS.API.INFO", "$JS.API.STREAM.INFO.KV_nexus_servers", "$JS.API.STREAM.INFO.KV_nexus_players",
          "$JS.API.CONSUMER.CREATE.KV_nexus_servers.>", "$JS.API.CONSUMER.DELETE.KV_nexus_servers.>",
          "$JS.API.CONSUMER.INFO.KV_nexus_servers.>", "$JS.FC.KV_nexus_servers.>",
          "$JS.API.DIRECT.GET.KV_nexus_servers.>", "$JS.API.STREAM.MSG.GET.KV_nexus_servers",
          "$JS.API.DIRECT.GET.KV_nexus_players.>", "$JS.API.STREAM.MSG.GET.KV_nexus_players", "$KV.nexus_players.*"
        ] },
        subscribe: { allow: ["nexus.player.assign", "nexus.player.message", "nexus.player.roles", "nexus.progression.*", "nexus.economy.wallet", "nexus.economy.loadout", "nexus.economy.entitlement", "nexus.broadcast",
          "nexus.party.>", "nexus.social.event", "nexus.server.lifecycle", "nexus.moderation.>", "_INBOX.>"{{ if .Values.growth.enabled }}, "nexus.growth.vote", "nexus.growth.party", "nexus.growth.reminder"{{ end }}] }
      }
    },
    {{- if not $perServer.enabled }}
    {{- $roles := list "agent" }}
    {{- if $moderation }}
    {{- $roles = append $roles "official" }}
    {{- end }}
    {{- range $role := $roles }}
    { user: {{ $role }}, password: $NATS_{{ upper $role }}_PASSWORD,
      permissions: {
        publish: { allow: ["nexus.server.heartbeat.*", "nexus.match.result", "nexus.match.result.*",
          "$JS.API.STREAM.INFO.KV_nexus_servers", "$KV.nexus_servers.*"] },
        # Role changes carry public display data; Paper refreshes permission bundles from them.
        subscribe: { allow: ["_INBOX.>", "nexus.player.roles", "nexus.progression.*", "nexus.economy.wallet", "nexus.economy.loadout", "nexus.economy.entitlement", "nexus.social.guild-tags"{{ if eq $role "official" }}, "nexus.moderation.punishment", "nexus.moderation.report"{{ end }}] }
      }
    },
    {{- end }}
    { user: lobby, password: $NATS_LOBBY_PASSWORD,
      permissions: {
        publish: { allow: [
          "nexus.server.heartbeat.*", "$KV.nexus_servers.*",
          "$JS.API.INFO", "$JS.API.STREAM.INFO.KV_nexus_servers", "$JS.API.STREAM.INFO.KV_nexus_players",
          "$JS.API.CONSUMER.CREATE.KV_nexus_servers.>", "$JS.API.CONSUMER.DELETE.KV_nexus_servers.>",
          "$JS.API.CONSUMER.INFO.KV_nexus_servers.>", "$JS.FC.KV_nexus_servers.>",
          "$JS.API.DIRECT.GET.KV_nexus_servers.>", "$JS.API.STREAM.MSG.GET.KV_nexus_servers",
          "$JS.API.DIRECT.GET.KV_nexus_players.>", "$JS.API.STREAM.MSG.GET.KV_nexus_players"
        ] },
        subscribe: { allow: ["nexus.server.heartbeat.*", "nexus.server.lifecycle", "nexus.seasonal.event.start", "nexus.seasonal.event.end", "nexus.player.assign", "nexus.player.roles", "nexus.progression.*", "nexus.economy.wallet", "nexus.economy.loadout", "nexus.economy.entitlement", "nexus.social.guild-tags", "_INBOX.>"{{ if $moderation }}, "nexus.moderation.punishment", "nexus.moderation.report"{{ end }}] }
      }
    }
    {{- end }}
  ]
}
{{- end -}}
