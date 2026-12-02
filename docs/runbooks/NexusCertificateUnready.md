# A certificate is unready or expires in under seven days

**Alert** `NexusCertificateUnready` · **Grafana** Nexus network

A cert-manager Certificate is unready or has fewer than seven days left. Compare expiry and the serving endpoint.

**Likely causes.** Failed ACME challenge, DNS propagation, invalid issuer credentials or rate limits.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" describe certificate "$CERT"
kubectl -n "$NS" get certificaterequest,order,challenge
openssl s_client -connect "$HOST:443" -servername "$HOST" </dev/null
```

Find the first failing ACME condition. Correct delegated DNS or issuer credentials, then wait for normal issuance. Verify the served chain and expiry before switching traffic.

## Escalation

Escalate to DNS/TLS on-call, immediately if expiry is within 24 hours.
