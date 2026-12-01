# Security policy

Use GitHub private vulnerability reporting for issues that could expose player data, bypass authentication or forwarding, grant Kubernetes access, or compromise the supply chain. Include affected versions, the affected component, reproduction details, expected impact and any mitigation you've verified. Use a disposable environment and redact credentials and personal data. [Private vulnerability reporting](https://github.com/InfinityZ25/nexus/security/advisories/new)

If private reporting is unavailable, contact a repository maintainer through a private channel and ask for a secure way to share details. Coordinate disclosure with the maintainers before publishing reproduction details. Use the public issue tracker for ordinary bugs.

Report against a current release or the `main` commit you tested. Include commit or image digests if available. For deployments, keep signing keys, runtime credentials, bootstrap credentials and world backups in restricted storage. Rotate exposed credentials and follow the [incident runbook](docs/operations.md).
