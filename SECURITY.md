# Security Policy

## Supported Versions

Security fixes are applied to the latest release and the current `master` branch. Older releases may not receive backported fixes.

## Reporting a Vulnerability

Please do not open a public issue for a suspected vulnerability. Report it privately through GitHub's private vulnerability reporting for this repository (Security tab > Report a vulnerability), if enabled. If that option is unavailable, contact a maintainer privately with the minimum details needed to reproduce the issue.

Please include the affected version, the protocol or module involved (for example SMTP, POP3, IMAP, the REST API, or the standalone/Docker setup), and reproduction steps with any real credentials or mail content removed.

## Safe Use

GreenMail is a test mail server, not a production mail system. Its mock services are designed for automated tests and local development.

- Do not expose GreenMail's SMTP, POP3, IMAP, or REST endpoints to untrusted networks or the public internet.
- Use throwaway test accounts and messages only; never route real mail or reuse real credentials with it.
- Bind services to loopback or a private test network where possible, and restrict access with firewall rules when other machines need to reach it.
- Treat captured test mail and logs as sensitive if they may contain tokens, password-reset links, or personal data from a test environment.
