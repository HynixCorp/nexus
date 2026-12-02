{{- define "nexus.growthEnv" -}}
{{- $growth := .Values.growth -}}
- {name: NEXUS_GROWTH_ENABLED, value: {{ $growth.enabled | quote }}}
{{- if $growth.enabled }}
{{- $config := mergeOverwrite (deepCopy $growth.config) (dict "discordEnabled" $growth.discord.linking "discordClientId" (toString $growth.discord.clientId) "discordGuild" $growth.discord.guild "discordRoles" $growth.discord.roles) }}
- {name: NEXUS_GROWTH_CONFIG, value: {{ $config | toJson | quote }}}
{{- if $growth.votifier.enabled }}
- {name: NEXUS_GROWTH_VOTE_LISTEN, value: {{ printf ":%d" (int $growth.votifier.port) | quote }}}
{{- if $growth.votifier.legacySecret }}
- {name: NEXUS_GROWTH_V1_KEY_FILE, value: /var/run/nexus/votifier/private.pem}
{{- end }}
{{- range $env, $ref := $growth.votifier.tokens }}
- name: {{ $env | quote }}
  valueFrom:
    secretKeyRef:
      name: {{ required "v2 token Secret name is required" $ref.name | quote }}
      key: {{ required "v2 token Secret key is required" $ref.key | quote }}
{{- end }}
{{- end }}
{{- if $growth.discord.webhookSecret }}
- name: NEXUS_GROWTH_DISCORD_WEBHOOK
  valueFrom:
    secretKeyRef:
      name: {{ $growth.discord.webhookSecret | quote }}
      key: webhook-url
{{- end }}
{{- if $growth.discord.botSecret }}
- name: NEXUS_GROWTH_DISCORD_BOT_TOKEN
  valueFrom:
    secretKeyRef:
      name: {{ $growth.discord.botSecret | quote }}
      key: bot-token
{{- end }}
{{- end }}
{{- end -}}
