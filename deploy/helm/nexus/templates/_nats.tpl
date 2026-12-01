{{- define "nexus.natsConfig" -}}
port: 4222
http_port: 8222

jetstream {
  store_dir: "/data"
}

# The server substitutes its Secret-backed environment variables at startup.
authorization {
  users: [
    { user: controlplane, password: $NATS_CONTROLPLANE_PASSWORD,
      permissions: {
        publish: { allow: ["nexus.>", "$JS.API.>", "$JS.FC.>", "$JS.ACK.>", "$KV.nexus_servers.>", "$KV.nexus_players.>"] },
        subscribe: { allow: ["nexus.>", "_INBOX.>"] }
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
        subscribe: { allow: ["nexus.player.assign", "nexus.player.message", "nexus.broadcast",
          "nexus.party.>", "nexus.server.lifecycle", "nexus.moderation.>", "_INBOX.>"] }
      }
    },
    { user: agent, password: $NATS_AGENT_PASSWORD,
      permissions: {
        publish: { allow: ["nexus.server.heartbeat.*", "nexus.match.result",
          "$JS.API.STREAM.INFO.KV_nexus_servers", "$KV.nexus_servers.*"] },
        subscribe: { allow: ["_INBOX.>"] }
      }
    },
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
        subscribe: { allow: ["nexus.server.heartbeat.*", "nexus.server.lifecycle", "nexus.player.assign", "_INBOX.>"] }
      }
    }
  ]
}
{{- end -}}
