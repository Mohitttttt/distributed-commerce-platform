{{- define "dcp.labels" -}}
app.kubernetes.io/part-of: dcp
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" }}
{{- end -}}

{{/* Labels of one bundled component; app.kubernetes.io/name is what NetworkPolicies select on. */}}
{{- define "dcp.componentLabels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/component: {{ .component }}
{{ include "dcp.labels" .root }}
{{- end -}}

{{- define "dcp.selector" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- end -}}

{{/* Pods allowed to reach a data store: every enabled service listed. */}}
{{- /* An empty `from` would admit every source, so with no peer enabled a selector matching
       nothing is emitted instead. */}}
{{- define "dcp.peers" -}}
{{- $root := .root -}}
{{- $enabled := list -}}
{{- range .services }}{{ if (index $root.Values . "enabled") }}{{ $enabled = append $enabled . }}{{ end }}{{ end -}}
{{- if not $enabled }}{{ $enabled = list "dcp-no-peer" }}{{ end -}}
{{- range $enabled }}
- podSelector:
    matchLabels:
      app.kubernetes.io/name: {{ . }}
{{- end }}
{{- end -}}

{{- define "dcp.secretRef" -}}
valueFrom:
  secretKeyRef:
    name: {{ .root.Values.secrets.name }}
    key: {{ .key }}
{{- end -}}
