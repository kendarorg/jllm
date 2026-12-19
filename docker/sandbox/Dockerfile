# Sandbox image: the python agent base (with openssl, needed when the daemon generates its TLS certificate on a remote
# Docker host) plus the run_js runner of the jllm-dockerjs plugin.
# Build:        docker build -t jllm-sandbox docker/sandbox   then set sandbox.docker.image=jllm-sandbox
# Multi-arch:   docker buildx build --platform linux/amd64,linux/arm64 -t REGISTRY/jllm-sandbox:TAG --push docker/sandbox
#               (native-image cannot cross-compile: build each platform natively, or accept QEMU, which is very slow)
# JVM runner:   docker build --build-arg JSRUNNER=jvm -t jllm-sandbox docker/sandbox
#               runs the same runner on a Temurin JRE instead of a native image: for build hosts whose CPU the GraalVM
#               builder image does not run on (it needs x86-64-v3), or where a native-image build is not wanted. Slower
#               start (a JVM per run) and a larger image; same protocol, launcher and limits.
#
# Pinning: every FROM is pinned by the digest of its multi-arch index, and docker/sandbox/check-digest.sh pins fails the
# CI when one is not. To bump a base, change tag and digest together (docker buildx imagetools inspect IMAGE:TAG shows
# the index digest). The built image itself is pinned by digest where it is deployed: publish it, write the digest it got
# into docker/sandbox/IMAGE_DIGEST, configure sandbox.docker.image=REGISTRY/jllm-sandbox@sha256:..., and verify with
# `sh docker/sandbox/check-digest.sh deployed REGISTRY/jllm-sandbox@sha256:...`.

# Runner variant: native (default) or jvm. Declared before the first FROM so a FROM line can use it.
ARG JSRUNNER=native

# Stage 1: the runner jar and its dependencies. Pure Java bytecode, so it runs on the build platform for any target.
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS jsrunner-jars
WORKDIR /build
COPY jsrunner/pom.xml .
RUN mvn -B -ntp -q dependency:go-offline
COPY jsrunner/src src
RUN mvn -B -ntp -q -o package

# Stage 2: GraalVM Community native-image on the target platform (amd64 or arm64). -march=compatibility keeps the
# binary runnable on any CPU of the architecture; the polyglot context is pre-initialized at build time to cut the cold
# start. Interpreter only: Community Edition native images have no JIT.
FROM ghcr.io/graalvm/native-image-community:25i5-25.0.5.0.3@sha256:2800b5bd11cbb9bf11c92591d05ea37d9a735522bdc0e86827302d998843ad79 AS jsrunner-native
WORKDIR /build
COPY --from=jsrunner-jars /build/target/jsrunner.jar /build/target/libs/ ./
RUN mkdir -p /out && native-image --no-fallback -O2 -march=compatibility \
      -Dpolyglot.image-build-time.PreinitializeContexts=js \
      -H:+ReportExceptionStackTraces \
      -cp "$(ls *.jar | tr '\n' ':')" \
      org.kendar.llm.jsrunner.JsRunner -o /out/runner

# Stage 2, alternative (JSRUNNER=jvm): the runner jars on a Temurin JRE. /out holds what lands in /opt/jllm/jsrunner:
# the JRE, the jars and a `runner` script that takes the same options as the native image (jsrun passes -Xmx).
FROM eclipse-temurin:21.0.9_10-jre-noble@sha256:d3eb69add1874bc785382d6282db53a67841f602a1139dee6c4a1221d8c56568 AS jsrunner-jvm
COPY --from=jsrunner-jars /build/target/jsrunner.jar /build/target/libs/ /out/lib/
RUN cp -a /opt/java/openjdk /out/jre \
    && printf '%s\n' '#!/bin/sh' \
       '# JVM variant of the run_js runner: the options of jsrun (-Xmx) go before the main class.' \
       'exec /opt/jllm/jsrunner/jre/bin/java -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xshare:auto \' \
       '  -Dpolyglot.engine.WarnInterpreterOnly=false "$@" \' \
       '  -cp "/opt/jllm/jsrunner/lib/*" org.kendar.llm.jsrunner.JsRunner' > /out/runner

# The runner chosen by JSRUNNER (native or jvm, declared at the top); only that stage is built.
FROM jsrunner-${JSRUNNER} AS jsrunner

# Stage 3: the sandbox image.
FROM python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016
RUN apt-get update && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends openssl zlib1g \
    && rm -rf /var/lib/apt/lists/*
# The runner has an OS user of its own (uid 1001); the agent's commands run as 1000:1000 and cannot signal it, read its
# run directories (mode 0700 under /tmp/jllm-js) or ptrace it. The server starts it with `docker exec -u jsrunner`.
RUN groupadd --gid 1001 jsrunner \
    && useradd --uid 1001 --gid 1001 --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin jsrunner
# root-owned and read-only for everyone else: neither user can replace the runner or the launcher
COPY --from=jsrunner --chown=root:root --chmod=0755 /out/ /opt/jllm/jsrunner/
COPY --chown=root:root --chmod=0755 jsrunner/jsrun jsrunner/jskill /opt/jllm/jsrunner/
