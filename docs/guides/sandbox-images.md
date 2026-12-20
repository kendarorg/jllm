# Sandbox images: requirements, building, publishing

How to make the Docker image a jllm sandbox container runs, where to put it, and how to tell jllm to use it. Read this
if you need tools in the sandbox (Maven, git, a compiler) or if you use a **remote Docker host**.

## 1. What jllm ships, and what it does not

- jllm **builds and publishes no image** and operates **no registry**. There is no `jllm/sandbox` image to pull.
- The default image is `python:3.12-slim`, pinned by digest (`HarnessConfig.Docker.DEFAULT_IMAGE`). Docker pulls it from
  Docker Hub the first time it is needed.
- The default image has **no `openssl`, no git, no bash, no compiler, no Maven**.
- The repository has one example Dockerfile: `docker/sandbox/Dockerfile` (the default image plus `openssl`); `scripts/tools/build-sandbox-image.sh [IMAGE] [--push]` builds, checks and optionally pushes it in one step.

## 2. What an image must contain

| Needed | When | Why |
|---|---|---|
| `python` (version 3, on `PATH` as `python`) | always | the container runs the daemon (`sandbox-agent.py`, standard library only) with `python -c ...` |
| `sh` | always | commands run through it |
| Python `ssl` module | remote Docker host with TLS | the daemon serves https. Present in every normal Python build |
| `openssl` command | remote Docker host with the **generated** certificate (the default) | the daemon makes its key and certificate with it. Not needed with `tlsCert` / `tlsKey` or `allowInsecure=true`, nor on local Docker |
| the tools your agent uses | as needed | git, Maven, a JDK, node... |

Also: the container runs as `1000:1000` (setting `sandbox.docker.user`) on a read-only root file system with only
`/tmp` and `/workspace` writable, with all capabilities dropped. Do not rely on writing elsewhere, nor on running as
root. The daemon script is not in the image: it travels in an environment variable at container creation, so you never
copy `sandbox-agent.py` into an image.

## 3. Building an image

Put a `Dockerfile` anywhere (the repository example is `docker/sandbox/Dockerfile`).

Minimal, with TLS support (the repository example):

```dockerfile
FROM python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016
RUN apt-get update && apt-get install -y --no-install-recommends openssl \
    && rm -rf /var/lib/apt/lists/*
```

Java builds with git (Debian/Ubuntu based Maven image; many already contain `openssl`, the line is harmless):

```dockerfile
FROM maven:3.9-eclipse-temurin-21
RUN apt-get update && apt-get install -y --no-install-recommends python3 git openssl \
    && rm -rf /var/lib/apt/lists/* \
    && ln -sf /usr/bin/python3 /usr/local/bin/python
```

Alpine based images use `apk add --no-cache python3 git openssl` (and `ln -sf /usr/bin/python3 /usr/bin/python`).

Build and check it before using it:

```
docker build -t registry.example.org/team/jllm-sandbox:1.0 docker/sandbox
docker run --rm --entrypoint sh registry.example.org/team/jllm-sandbox:1.0 -c "python --version && command -v openssl && command -v sh"
```

All three must print something. For a TLS image also run `docker run --rm --entrypoint python <image> -c "import ssl"`.

The `run_js` runner in the image is a GraalVM native image by default. The GraalVM builder image needs an x86-64-v3
CPU (AVX2) on amd64; on an older build host, or to skip the native-image build, add `--build-arg JSRUNNER=jvm`: the
same runner then runs on a Temurin JRE inside the image (same protocol, launcher and limits; a JVM start per script run
and a larger image). The real-Docker tests of `jllm-dockerjs` pick it by themselves on such a host
(`-Djllm.dockerjs.runner=native|jvm` forces one).

## 4. Where the image has to be: the registry

Docker pulls an image **on the machine that runs the Docker daemon**, not on the machine that runs jllm. For a remote
Docker host that means the remote host itself must be able to get the image.

1. Choose a registry you control or trust: your company registry, GitHub Container Registry (`ghcr.io`), GitLab
   registry, Harbor, ECR/GCR/ACR, or a private `registry:2`. Docker Hub works too. jllm does not care which.
2. Tag the image with the registry name, push it:
   ```
   docker login registry.example.org
   docker push registry.example.org/team/jllm-sandbox:1.0
   ```
3. Make the Docker host able to pull it. Run `docker login registry.example.org` **as the user the Docker daemon is
   reached as, on that host** (or configure the host's credential helper). A private registry the host cannot log into
   makes the first sandbox start fail with a pull error.
4. Take the digest and use it, so the content cannot move:
   ```
   docker inspect --format '{{index .RepoDigests 0}}' registry.example.org/team/jllm-sandbox:1.0
   # registry.example.org/team/jllm-sandbox@sha256:...
   ```
5. Without any registry, for one remote host: `docker save image | ssh host docker load` puts the image on that host. A
   `docker -H ssh://host load` does the same. Then the image name is whatever you tagged it; nothing is pulled. This does
   not scale to several hosts.

jllm runs `docker create` with the image name and lets Docker pull it if missing. It does not authenticate to
registries for you.

## 5. Telling jllm to use it

**CLI** (one image for the sandbox):
- flag `--docker-image registry.example.org/team/jllm-sandbox@sha256:...`, or
- setting `sandbox.docker.image` in the settings file.

**Web** (images are an admin list, per role): Administration, Images (or `GET`/`PUT /api/admin/sandbox/images`) stores
`web.sandboxImages`:

```json
{"images": [{"name": "java", "image": "registry.example.org/team/jllm-sandbox", "digest": "sha256:...", "mode": "exposed"}]}
```

- `mode`: `isolated` for `docker-isolated` roles (hardened profile, no network), `exposed` for `docker-open` roles.
- An image written without a digest is a floating tag: the admin UI warns, because a tag can be repointed.
- A role names images from the list and a `defaultImage`. See [the web sandbox section](sandbox.md#allowed-images-per-role).

Changing the image recreates the container at its next start (the image is part of its configuration hash); files in a
mounted project or the volume are kept, tools installed by hand inside the container are lost.

## 6. Remote Docker host checklist

1. The image has `python`, `sh`, the `ssl` module and **`openssl`** (or you use `tlsCert` / `tlsKey`).
2. The image is pullable on the Docker host (section 4), or loaded there with `docker save | docker load`.
3. `sandbox.docker.remote=true` (CLI `--docker-remote`) and the address `sandbox.docker.remoteHost` if it differs from
   `DOCKER_HOST`.
4. Secure the Docker API itself: `DOCKER_HOST=ssh://user@host`, or `tcp://` with `DOCKER_TLS_VERIFY=1` and certificates.
   jllm reads the daemon's certificate and token over that channel, so a plain `tcp://` API defeats the pin.
5. Set `sandbox.docker.bindAddress` (private interface) and/or `sandbox.docker.allowedClients`, and a firewall rule for
   the published port.
6. Start a sandbox and run any command. The first start is slower (pull). See [the remote section](sandbox.md#remote-docker).

## 7. Distributing an image (short version)

- **Each Docker host gets the image on its own.** A host pulls from a registry (it needs network access to it, and a
  `docker login` for a private one) or has the image loaded by hand (`docker save | docker load`, section 4). jllm does
  nothing about it: it names the image, the host's Docker does the rest.
- **Local Docker:** `docker build -t my-sandbox .` is enough; the image is in the local store and no registry is involved.
- **Several or remote hosts:** build once, `docker tag` with the registry name, `docker push`, and let every host pull
  from that registry. Use the digest (`name@sha256:...`) in jllm's settings so every host runs identical content.
- **Updating:** push under a new tag, take its new digest, change `sandbox.docker.image` (or the entry of
  `web.sandboxImages`). Containers are recreated at their next start.
- jllm's built-in default stays `python:3.12-slim` from Docker Hub. It has no `openssl`, so a remote host with the
  generated certificate needs your own image (or `tlsCert` / `tlsKey`).

## 8. Troubleshooting

| Symptom | Cause |
|---|---|
| "The sandbox daemon in ... did not become ready. Does the image have python3 and sh, openssl ..." | missing `python`, `sh`, `openssl` or the `ssl` module. `docker logs <container>` shows the daemon's message ("the image has no openssl") |
| `pull access denied`, `manifest unknown` | the Docker host cannot pull the image: wrong name/tag, or no `docker login` on that host |
| daemon starts, jllm cannot connect (remote) | firewall, `bindAddress`, `allowedClients`, or a proxy (Docker Desktop, userland proxy) between jllm and the host |
| `python: not found` although `python3` exists | the image has only `python3`: add the `ln -s` of section 3 |
| permission denied writing outside `/workspace` or `/tmp` | root file system is read-only and the user is `1000:1000` by design |
