# Security Policy

## Supported versions

HandyEvent is currently pre-release software. Until the first tagged release, security fixes target
the latest development version only.

## Reporting a vulnerability

Use GitHub's **Report a vulnerability** / private security advisory flow for vulnerabilities that
could expose recordings, bypass the WiFi download token, send unsafe commands to unknown USB
devices, or corrupt recorded data.

If private reporting is not enabled, open a minimal issue requesting a private contact channel. Do
not include exploit steps, tokens, recordings, private device protocols, or personal data in a public
issue.

Please include, when safe:

- affected commit or version;
- phone, Android version, camera model, firmware, and connection method;
- impact and required attacker access;
- a minimal reproduction without sensitive data;
- whether the issue affects USB control, RAW integrity, local WiFi transfer, or exported files.

## Security boundaries

- Unknown USB devices must never receive unverified initialization commands.
- WiFi transfer uses a random URL token but remains unencrypted HTTP and is intended only for a
  trusted local network.
- Performance or preview success is not proof of RAW integrity; both host-side loss and source
  timeline gaps must be checked.
- Do not publish firmware, packet captures, models, or vendor documents unless redistribution rights
  are known.
