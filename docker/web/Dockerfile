# jllm-web image: non-root, read-only root file system (writable: /data volume and /tmp tmpfs), no secrets baked in.
# Build with scripts/tools/build-web-image.sh (stages the jar and the SQL store jars in the build context, here
# target/web-image). Base pinned by digest (eclipse-temurin 21.0.9_10-jre-noble); update tag and digest together.
ARG BASE=eclipse-temurin:21.0.9_10-jre-noble@sha256:d3eb69add1874bc785382d6282db53a67841f602a1139dee6c4a1221d8c56568

# PostgreSQL JDBC driver: never bundled in the jar (licence terms are the project's); fetched here and checked against
# the SHA-256 of its manifest.
FROM ${BASE} AS drivers
COPY lib-ext/manifests/postgres.manifest /tmp/postgres.manifest
RUN set -eu; \
    line=$(tr -d '\r' < /tmp/postgres.manifest | grep -E '^[0-9a-f]{64}  ' | head -1); \
    sum=${line%%  *}; path=${line#*  }; \
    mkdir -p /out; \
    curl -fsSL -o "/out/$(basename "$path")" "https://repo1.maven.org/maven2/$path"; \
    echo "$sum  /out/$(basename "$path")" | sha256sum -c -; \
    cp /tmp/postgres.manifest /out/postgres.manifest

FROM ${BASE}
# pull Ubuntu security fixes newer than the pinned base (apt, openssl, brotli)
RUN apt-get update && apt-get upgrade -y --no-install-recommends && rm -rf /var/lib/apt/lists/*
# fixed uid/gid so volume ownership is predictable (chown the volume to 10001 or use the named volume of the compose file)
RUN groupadd --gid 10001 jllm && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin jllm \
    && mkdir -p /opt/jllm/lib-ext/sql /opt/jllm/lib-ext/cluster /data \
    && chown 10001:10001 /data
COPY --chown=root:root jllm-web.jar /opt/jllm/jllm-web.jar
COPY --chown=root:root lib-ext/sql/ /opt/jllm/lib-ext/sql/
COPY --chown=root:root lib-ext/cluster/ /opt/jllm/lib-ext/cluster/
COPY --from=drivers --chown=root:root /out/ /opt/jllm/lib-ext/
RUN chmod -R a=rX /opt/jllm
USER 10001:10001
WORKDIR /data
VOLUME ["/data"]
EXPOSE 8080
# Everything that writes goes under /data (webauth, SQLite if used, chats and their sandbox work dirs) or /tmp.
# server.address: the proxy reaches the container, so it listens on all interfaces; that makes JLLM_TOKEN_KEY mandatory
# (the server refuses to start without it). Secrets come from the environment at run time (see deploy/compose).
ENV SERVER_ADDRESS=0.0.0.0 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Djava.io.tmpdir=/tmp"
HEALTHCHECK --interval=15s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8080/api/health/ready >/dev/null || exit 1
ENTRYPOINT ["java", "-Dloader.path=/opt/jllm/lib-ext/sql,/opt/jllm/lib-ext/cluster,/opt/jllm/lib-ext", "-jar", "/opt/jllm/jllm-web.jar", \
            "--jllm.webauth-dir=/data/webauth", "--jllm.chats-dir=/data/chats", \
            "--jllm.sql.driver-dir=/opt/jllm/lib-ext"]
