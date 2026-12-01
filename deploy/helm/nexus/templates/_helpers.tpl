{{- define "nexus.fullname" -}}
{{- .Release.Name | trunc 40 | trimSuffix "-" -}}
{{- end -}}

{{- define "nexus.labels" -}}
app.kubernetes.io/name: nexus
app.kubernetes.io/instance: {{ .Release.Name | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service | quote }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | quote }}
{{- end -}}

{{- define "nexus.selector" -}}
app.kubernetes.io/name: nexus
app.kubernetes.io/instance: {{ .root.Release.Name | quote }}
app.kubernetes.io/component: {{ .component | quote }}
{{- end -}}

{{- define "nexus.image" -}}
{{- printf "%s/%s:%s" .root.Values.global.imageRegistry .image (default .root.Chart.AppVersion .root.Values.global.imageTag) -}}
{{- end -}}

{{- define "nexus.jwtSecret" -}}
{{- if .Values.auth.jwt.privateKeyPEM -}}
{{- include "nexus.fullname" . -}}-jwt
{{- else -}}
{{- required "auth.jwt.existingSecret is required unless auth.jwt.privateKeyPEM is set" .Values.auth.jwt.existingSecret -}}
{{- end -}}
{{- end -}}

{{- define "nexus.runtimeSecret" -}}
{{- if .Values.auth.runtime.inline.enabled -}}
{{- include "nexus.fullname" . -}}-runtime
{{- else -}}
{{- required "auth.runtime.existingSecret is required" .Values.auth.runtime.existingSecret -}}
{{- end -}}
{{- end -}}

{{- define "nexus.natsEnv" -}}
- name: NEXUS_NATS_URL
{{- if .Values.nats.enabled }}
  value: {{ printf "nats://%s-nats:4222" (include "nexus.fullname" .) | quote }}
{{- else if .Values.nats.existingSecret.name }}
  valueFrom:
    secretKeyRef:
      name: {{ .Values.nats.existingSecret.name | quote }}
      key: {{ .Values.nats.existingSecret.key | quote }}
{{- else }}
  value: {{ required "nats.externalURL or nats.existingSecret.name is required when nats.enabled=false" .Values.nats.externalURL | quote }}
{{- end }}
{{- end -}}

{{- define "nexus.controlplaneURL" -}}
{{- printf "http://%s-controlplane:8080" (include "nexus.fullname" .) -}}
{{- end -}}

{{- define "nexus.s3Endpoint" -}}
{{- if .Values.minio.enabled -}}
{{- printf "http://%s-minio:9000" (include "nexus.fullname" .) -}}
{{- else -}}
{{- .Values.s3.endpoint -}}
{{- end -}}
{{- end -}}

{{- define "nexus.podPlacement" -}}
{{- with .root.Values.global.imagePullSecrets }}
imagePullSecrets:{{ toYaml . | nindent 2 }}
{{- end }}
{{- with .component.nodeSelector }}
nodeSelector:{{ toYaml . | nindent 2 }}
{{- end }}
{{- with .component.tolerations }}
tolerations:{{ toYaml . | nindent 2 }}
{{- end }}
{{- end -}}

{{- define "nexus.restricted" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: [ALL]
{{- end -}}
