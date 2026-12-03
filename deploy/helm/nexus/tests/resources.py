#!/usr/bin/env python3
"""Check admission requirements on the chart's explicit pod specifications."""
import pathlib
import subprocess

import yaml

chart = pathlib.Path(__file__).resolve().parents[1]
for values in ("values.yaml", "values-dev.yaml", "values-prod.yaml"):
    manifest = subprocess.check_output([
        "helm", "template", "budget-test", str(chart), "--kube-version", "1.35.0", "-f", str(chart / values),
        "--set", "autoscaler.enabled=true",
    ])
    for obj in yaml.safe_load_all(manifest):
        if not obj or obj["kind"] not in ("Pod", "Deployment", "DaemonSet", "StatefulSet", "Job"):
            continue
        pod = obj["spec"] if obj["kind"] == "Pod" else obj["spec"]["template"]["spec"]
        for container in pod.get("initContainers", []) + pod["containers"]:
            budget = container.get("resources", {})
            assert {"cpu", "memory"} <= budget.get("requests", {}).keys() and "memory" in budget.get("limits", {}), (
                values, obj["metadata"]["name"], container["name"], budget
            )
