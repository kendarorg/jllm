# TLS for the in-container sandbox daemon

NO RETROCOMPATIBILITY

## Goal

Make the connection between jllm and `sandbox-agent.py` (the HTTP daemon inside the sandbox container) confidential and
authenticated when it crosses a network, so a remote Docker host no longer means "SSH tunnel or trusted network only".
Local Docker (loopback, or the exec tunnel for no-network containers) is unchanged.

## Status

IMPLEMENTED (see `docs/guides/sandbox.md`, remote section). Notes: `allowInsecure` now defaults to `false`; no image ships
with openssl, so `docker/sandbox/Dockerfile` builds one. The text below describes the state before the change.

Before the change, verified in code:
- `sandbox-agent.py` serves plain HTTP. Auth is one header (`X-Jllm-Token`), a random token made per container in
  `ContainerRegistry.create` and passed as the env var `JLLM_TOKEN`; it is visible in `docker inspect` and is read back
  from the container (`ContainerRegistry`, token recovery on reattach; `WorkspaceBackups` blanks it in the committed
  image with `--change "ENV JLLM_TOKEN="`).
- The client side is already half done: `DaemonClient` accepts `https://` in `sandbox.docker.remoteHost`, builds an
  `SSLContext` from `sandbox.docker.trustStore` / `trustStorePassword`, and refuses plain http to a non-loopback host
  unless `sandbox.docker.allowInsecure=true` (warns once per host). So "TLS in front of the daemon" (a reverse proxy)
  already works; what is missing is TLS in the daemon itself and the certificate lifecycle.
- Remote containers publish the daemon port on `0.0.0.0` of the Docker host (`-p 0.0.0.0::<port>`), local ones on
  `127.0.0.1`.
- The agent code reaches a remote host as `JLLM_AGENT_B64` in the env of the container (no bind mount).

## Decisions (reviewed one by one)

1. **Bind address**: new `sandbox.docker.bindAddress`, a single IP, default `0.0.0.0` for a remote host (`127.0.0.1` for
   a local one). New `sandbox.docker.allowedClients`, a list of CIDRs, default empty (allow all). The daemon checks the
   peer address at accept time and drops the connection before the TLS handshake if it is not listed. This is defence
   in depth: with the Docker userland proxy or Docker Desktop the daemon sees the bridge gateway IP, not the client.
   The real boundary is the private interface (`bindAddress`) or the firewall / security group. Docs and a startup
   warning say that a real environment must set `allowedClients` or a private `bindAddress`. After start, jllm connects
   to its own container once; if that fails it reports the proxy/allow-list problem instead of leaving a broken sandbox.
2. **No mutual TLS.** The pinned server certificate plus the `X-Jllm-Token` header is the whole authentication.
   No `JLLM_TLS_CLIENT_CA`, no client key in `DaemonClient`.
3. **The agent generates everything at startup**: EC P-256 keypair, self-signed certificate (openssl, in the container)
   and the token. They are written to tmpfs (`/dev/shm`, mode 0600), never to the image layer, never in env, so they
   are absent from `docker inspect` and from `docker commit` images. jllm reads the public certificate, its SHA-256
   fingerprint and the token back through `docker exec` (the Docker API channel is the trust root). `JLLM_TOKEN` as env
   var and the `--change "ENV JLLM_TOKEN="` blanking in `WorkspaceBackups` are removed. The sandbox image must contain
   `openssl` and the Python `ssl` module; the agent checks both at start and fails with a clear message, never serves
   plain when TLS was requested.
4. **Pin mode ignores hostname.** The client trusts exactly one certificate, by SHA-256 fingerprint, through an
   `X509ExtendedTrustManager` (so the JDK does no hostname check). The generated certificate is `CN=jllm-sandbox`, no
   SAN. `notBefore` is a few minutes in the past (clock skew), `notAfter` capped at 30 days. On reattach jllm re-reads
   the certificate; if it is expired or the `jllm.config` label does not match, the container is replaced.
5. **Operator-supplied alternative**: `sandbox.docker.tlsCert` / `tlsKey` (CA-signed cert for the Docker host name).
   The daemon loads them instead of generating, and the existing `trustStore` plus normal hostname verification apply.
6. **Defaults**: for a remote host (`sandbox.docker.remote=true`) TLS is selected automatically. `allowInsecure=true`
   remains the explicit opt-out, with the existing warning. A plain `tcp://` `DOCKER_HOST` makes the pin worthless
   (the exec channel can be altered), so jllm warns about it (Docker API TLS stays the operator's job).

## Design summary

- Daemon serves TLS (`ssl.SSLContext`, TLS 1.2+) when started with TLS enabled; the certificate/key come from the
  tmpfs files it generated, or from the operator-supplied files.
- Client: per-client `SSLContext`; fingerprint pin for generated certs, truststore for operator certs.
- Startup race: the certificate does not exist until the agent is up; jllm polls via exec with a timeout and fails
  closed.
- **Not in scope**: Docker API TLS itself, the exec tunnel used for no-network containers (stays plain: it never leaves
  the machine), the web front end TLS (TODO section 2, web application).

Risks: key/token exposure through `docker inspect` or process listing (tmpfs + exec, tested by checking the create
command line); clock skew; Python `ssl` or `openssl` missing in an image; fingerprint pin lost after a jllm restart
(re-read through exec); `allowedClients` unreliable behind the userland proxy (self-check).

## Remaining tasks

1. `sandbox-agent.py`: generate keypair, self-signed cert and token into `/dev/shm` at start; TLS context; operator
   cert variant; `allowedClients` check at accept; fail clearly if `ssl` or `openssl` is unavailable; `--selftest`.
   Add `openssl` to the sandbox image.
2. Settings: `sandbox.docker.tlsCert` / `tlsKey` / `bindAddress` / `allowedClients` in `DockerSettings` and
   `HarnessConfig.Docker` (settings merge, `SandboxPolicy`, `HarnessSettingsBuilder`), documented defaults.
3. Java: `AgentCertificate` (reads certificate, fingerprint and token through exec), `DaemonClient` pinning
   `X509ExtendedTrustManager`; `ContainerRegistry.create` and reattach (no `JLLM_TOKEN` env, new publish arguments,
   self-check); remove the token blanking in `WorkspaceBackups`. Change signatures and fix callers.
4. Tests (no Docker, no real Python agent; Windows/Linux/macOS): in-process `HttpsServer` fake proving the pin accepts
   the right cert, rejects another one and ignores hostname; plain-http refusal for a non-loopback host;
   `allowInsecure` warning; settings round trip; token/key absent from the container create command line and from the
   backup image command; `allowedClients` parsing. Python-side: the agent `--selftest`, run by CI where Python exists,
   never required to build.
5. Docs: `docs/guides/sandbox.md` remote section (what is automatic, the fingerprint pin, the operator-cert variant,
   `bindAddress` / `allowedClients`), `roadmap-and-limits.md` (drop "remote daemon is plain HTTP"),
   `securing-and-enterprise-setup.md`; feed `plans/secdoc.md`. Until this lands, the interim documented rule stays:
   SSH tunnel or trusted network only.
6. TODO.md: remove the "Remote Docker daemon" section when done.

Related: `docs/guides/sandbox.md` (executor, `ContainerRegistry`, `DaemonClient`; this plan only touches the
transport and the container-creation arguments).
