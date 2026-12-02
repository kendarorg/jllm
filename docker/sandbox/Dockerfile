# Sandbox image with openssl, needed when the daemon generates its TLS certificate (remote Docker host).
# Same base as HarnessConfig.Docker.DEFAULT_IMAGE. Build: docker build -t jllm-sandbox docker/sandbox
# then set sandbox.docker.image=jllm-sandbox (it must be present on the Docker host).
FROM python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016
RUN apt-get update && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends openssl \
    && rm -rf /var/lib/apt/lists/*
