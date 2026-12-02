# A container is in crash backoff

**Alert** `NexusPodCrashLoop` · **Grafana** Nexus network

Kubelet reports repeated container backoff. Identify pod, container and previous termination reason.

**Likely causes.** OOM kill, invalid configuration, missing Secret or a failing startup dependency.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" describe pod "$POD"
kubectl -n "$NS" logs "$POD" -c "$CONTAINER" --previous
```

Preserve previous logs. Correct the invalid setting or roll back the affected compatible image. For snapshot worlds, keep the pod and its emptyDir while verifying its recovery save.

## Escalation

Escalate repeated OOMs to capacity on-call or startup regressions to the component owner.
