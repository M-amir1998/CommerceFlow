{{/* Common labels for every object of one service. */}}
{{- define "commerceflow.labels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/part-of: commerceflow
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version }}
{{- end -}}

{{- define "commerceflow.selector" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- end -}}

{{- define "commerceflow.image" -}}
{{- $g := .root.Values.global.image -}}
{{- if $g.registry -}}
{{ printf "%s/%s:%s" $g.registry .name $g.tag }}
{{- else -}}
{{ printf "commerceflow/%s:%s" .name $g.tag }}
{{- end -}}
{{- end -}}
