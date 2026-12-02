# A verified route lost DNS proof or multiple new claims failed proof

**Alert** `NexusDomainVerificationFailed` · **Grafana** Nexus network

A verified alias failed revalidation or new claims repeatedly lacked proof. Check the stage label and the affected owner’s pending claims.

**Likely causes.** Incorrect TXT token, CNAME target changed, resolver timeout or incomplete DNS propagation.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
nexusctl servers get "$SERVER"
nexusctl servers resolve "$HOST"
dig +short TXT "_nexus-verify.$HOST"
dig +short CNAME "$HOST"
```

Compare authoritative DNS with the target shown in the owner view. Have the domain owner correct the record and wait for the retry/backoff pass. Keep the dedicated hostname available during propagation.

## Escalation

Escalate widespread resolver failures to networking and individual claim disputes to hosting support.
