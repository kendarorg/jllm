# Least privilege for the Docker API credentials

Whoever holds the Docker API credentials of a host controls every container on it, including every user's sandbox
([Sandboxes](../guides/sandbox.md#remote-docker)). The web node holds those credentials, so this recipe makes a leak
of them cost as little as possible. jllm does not check any of this at run time: it is deployment work.

## What jllm does with the credentials

- It runs the Docker CLI against a host: the process's own `DOCKER_HOST` or docker context (the *main* host), or, for the
  hosts of the admin allowlist (`web.dockerHosts`, Administration, Docker hosts), `-H <host>` in front of each command.
- The verbs the sandbox code issues (from `libs/core/jllm-harness-sandbox-docker`): `run`, `exec`, `start`, `stop`, `rm`
  (`-f -v`), `ps`, `port`, `network` (including `rm`), `volume`, `inspect`, `logs`, `commit`, `image`, `rmi`, `info`,
  `version`. It starts containers with flags such as `--cap-drop`, `--runtime`, `--security-opt`, memory, cpus and pids limits.
- An allowlist entry has `name`, `host`, `trustStore`, `trustStorePassword` (an `env:NAME` reference) and `allowInsecure`.
  The truststore is for the sandbox daemons in the containers, not a Docker API client certificate. There is no field for a
  per-host client certificate: a `tcp://` host uses the one the process's Docker CLI environment gives
  (`DOCKER_TLS_VERIFY`, `DOCKER_CERT_PATH`, a context), so every `tcp://` host shares it. A plain `tcp://` host is refused unless
  `sandbox.docker.allowInsecure=true`.

## Recipe

1. **Dedicated hosts.** Run sandboxes on Docker hosts that carry nothing else: no other workloads, no secrets, no
   mounts of shared storage, no route to internal networks or to the cloud metadata address (see
   [sandbox for strangers](open-test-recipes.md#sandbox-for-strangers-checklist)). Never use the web node as a sandbox host in a shared deployment.
2. **Rootless Docker** on those hosts, under an unprivileged account used for nothing else
   ([Sandboxes, deployment](../guides/sandbox.md#deployment-rootless-docker-networks-and-egress)). A rootful daemon makes a
   sandbox escape a host root escape.
3. **Transport.** Prefer `ssh://user@host` in the allowlist: each host can then have its own SSH key (through the SSH
   configuration of the web service user) and revoking it is deleting one `authorized_keys` line. For `tcp://` use the
   Docker daemon's own TLS with client certificate verification (`--tlsverify`), never plain `tcp://`, and remember all
   `tcp://` hosts share one client certificate in the web process.
4. **Where the credentials live.** In the home or the docker context of the unprivileged service user that runs the
   web node, mode 0600, outside the application directory and outside backups of the web node.
   Secrets in the settings go as `env:NAME` references only. In the container image, mount
   them read-only as a secret; the image carries no Docker CLI today (see the [image notes](deployment.md#container-image-and-compose)).
5. **Network.** Allow the Docker API port, or SSH, from the web node only (firewall or security group). Set
   `sandbox.docker.bindAddress` to a private address and `sandbox.docker.allowedClients` to the web node's CIDR for the
   sandbox daemon ports (the daemon refuses an empty list when published on all interfaces).
6. **One credential per trust level.** Use separate hosts, with separate credentials, for roles of different trust (for
   example `trial` against staff), and point users at them with the per-user docker host override (`PUT
   /api/admin/users/{id}/docker-host`, an allowlist name only). A host a user points at cannot be removed from the allowlist.
7. **Narrow the API (optional, not tested with jllm).** A filtering proxy in front of the daemon that allows only the verbs
   listed above and refuses privileged flags would shrink the blast radius further. It has to pass `exec` and the
   published ports; test it with the integration tests before relying on it.
8. **Rotate and revoke.** Rotate the SSH key or client certificate on a schedule and at once after a suspected leak or a
   departure of an administrator. After rotating, check `GET /api/admin/health` and run one sandbox command per host.

## Verify

- From the web node: `docker -H <host> info` works; from any other machine it does not.
- On the sandbox host: `docker ps` shows only jllm containers (label-based; the registry finds them by their Docker labels).
- The credentials file is not world-readable and not in a backup or an image layer.
- The service user of the web node is not in the `docker` group of the web node itself.
- Acceptance criteria 5 to 8 of the [threat model](threat-model-and-acceptance.md#3-acceptance-criteria-before-sensitive-workloads) are met.

## Not covered

No mutual TLS between jllm and the sandbox daemon (deferred, see the threat model); no check that the daemon is rootless;
no per-host Docker client certificate in the allowlist; credential rotation is a manual operation.
