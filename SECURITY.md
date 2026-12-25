# Security Policy

## Current security model

SnapVision is currently a **trusted-LAN beta**.

- Discovery beacons are unauthenticated UDP broadcasts.
- Camera/control commands use plaintext TCP without authentication.
- Video is plaintext H.264 over UDP; decoded JPEG/MJPEG is plaintext HTTP.
- Raw RGB shared memory is readable by processes that can access the same OS user/memory object.
- The gateway binds to loopback by default and has no user authentication. Anyone who can reach its HTTP management routes can view or control configured cameras.
- Read-only cross-origin HTTP is disabled unless an explicit origin allow-list is provided. Never use `*` on an untrusted network.

Do **not** expose the gateway on `0.0.0.0`, the phone control port, or raw UDP video ports to the public internet. Use only on an isolated/trusted network or behind an authenticated, encrypted tunnel/gateway that you control.

Fixes are being considered for device pairing, per-device credentials, authenticated control messages, replay protection, encryption, rate limits and explicit revocation. Until then, do not use SnapVision for safety-critical, medical, surveillance-in-public, or untrusted-network deployments.

## Reporting a vulnerability

Please do not publish exploitable details in a public issue before a fix is available. Use the repository host's private vulnerability-reporting channel (for example GitHub Security Advisories → **Report a vulnerability**) or contact the maintainers privately.

Include affected version/commit, platform, reproduction steps, impact, and any suggested mitigation. Avoid attaching real camera frames, serial numbers, private IPs, credentials or runtime device lists; use synthetic/sanitized evidence.

## Scope

In scope: Android app, gateway HTTP/raw shared-memory boundary, discovery/control/video protocol implementations, packaging and default configuration.

Out of scope: vulnerabilities requiring an already-compromised host or same-user malware, third-party dependencies (report upstream and notify us), denial of service by flooding the trusted LAN, and legal/patent questions.
