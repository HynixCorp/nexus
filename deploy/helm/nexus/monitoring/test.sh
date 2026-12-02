#!/usr/bin/env bash
# Run with helm, promtool, Python 3 and PyYAML installed.
set -euo pipefail
chart=$(cd "$(dirname "$0")/.." && pwd)
runbooks="$chart/../../../docs/runbooks"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
args=(--kube-version 1.35.0 --set monitoring.enabled=true,postgres.cnpg.enabled=true,autoscaler.enabled=true
      --set postgres.cnpg.backups.enabled=true,postgres.cnpg.backups.destinationPath=s3://nexus-drill)
helm lint --strict "$chart" "${args[@]}"
# Simulate an upgrade that reuses values from before operations settings existed.
helm template nexus "$chart" -n nexus --set monitoring.enabled=true,postgres.cnpg.enabled=true \
  --set smokeTest=null,postgres.cnpg.backups=null,monitoring.runbookBaseURL=null,monitoring.errorBudgets=null >/dev/null
helm template nexus "$chart" -n nexus "${args[@]}" > rendered.yaml
python3 - "$runbooks" <<'PY'
import json
import sys
from pathlib import Path
import yaml

docs = [d for d in yaml.safe_load_all(Path('rendered.yaml').read_text()) if d]
resources = {d['kind'] for d in docs}
assert {'PodMonitor', 'ServiceMonitor', 'ObjectStore', 'ScheduledBackup'} <= resources
rule, = [d['spec'] for d in docs if d['kind'] == 'PrometheusRule']
Path('rules.yaml').write_text(yaml.safe_dump(rule))
for group in rule['groups']:
    for entry in group['rules']:
        if 'alert' in entry:
            name = entry['annotations']['runbook_url'].split('/')[-1]
            assert name == entry['alert'] + '.md' and (Path(sys.argv[1]) / name).is_file(), name
cm, = [d for d in docs if d['metadata']['name'] == 'nexus-dashboard']
assert len(cm['data']) == 5
expressions = []
for raw in cm['data'].values():
    dashboard = json.loads(raw)
    for panel in dashboard['panels']:
        for target in panel['targets']:
            expressions.append({'record': 'dashboard_test_' + str(len(expressions)),
                                'expr': target['expr'].replace('$namespace','nexus').replace('$server','example')})
Path('dashboard-rules.yaml').write_text(yaml.safe_dump({'groups':[{'name':'dashboard','rules':expressions}]}))
PY
promtool check rules rules.yaml dashboard-rules.yaml
cp "$chart/monitoring/test-rules.yaml" test-rules.yaml
promtool test rules test-rules.yaml
