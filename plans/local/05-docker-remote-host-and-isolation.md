# Docker sandbox: remote host tests, least privilege, stronger isolation

Follow-up of the sandbox and hardening work (closed #28, #29, #31, #32).

- [ ] TLS tests against a real remote Docker host: expiry and rotation, daemon restart, network interruption, concurrent create and cleanup, IPv4 and IPv6 bind, `allowedClients` drop, rootless Docker, escape attempts.
- [ ] Least privilege for the Docker API credentials (they control every sandbox host and all users' containers); recipe exists, operator work on real hosts open.
- [ ] Runtime selection beyond `sandbox.docker.runtime` (gVisor and Kata work through it); Sysbox and userns-remap open; test gVisor.
- [ ] Mutual TLS: deferred. Revisit when daemons are reachable from outside a private network, or a leaked token must not be enough; client certificate rotation joins the existing certificate rotation.
- [ ] Open-test checklist: dedicated hosts cut from internal networks and the cloud metadata address, rootless, `none` network or allowlisting egress proxy.
