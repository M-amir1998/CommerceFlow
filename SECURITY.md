# Security policy

CommerceFlow is a learning project. It is **not** production software, has not been audited and
makes no compliance claims (including PCI DSS). Payments are entirely simulated. The system must
never be given real card numbers, credentials or personal data.

## Reporting a vulnerability

Please report suspected vulnerabilities privately through GitHub's
[private vulnerability reporting](https://github.com/M-amir1998/CommerceFlow/security/advisories/new)
rather than in a public issue. Include steps to reproduce and the affected commit. This is a
spare-time project, so responses are best effort.

## Scope and secure-by-default rules

- Local services bind to `127.0.0.1` by default. Containers opt in to `0.0.0.0` explicitly.
- Error responses never include stack traces or internal messages.
- Only placeholder values belong in `.env.example`. Real `.env` files are git-ignored.
- The planned threat model (broken object-level authorization, injection, token misuse, replay,
  event poisoning, denial of service) will live in `docs/security/threat-model.md`.
