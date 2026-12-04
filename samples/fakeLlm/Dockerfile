# Builds jllm from source with the official release script, adds GraalJS (community edition, no licence prompt) and
# produces one runtime image used by both the web and the CLI. Build context: the repository root (see docker-compose.yml).
FROM maven:3.9-eclipse-temurin-21 AS build
RUN apt-get update && apt-get install -y --no-install-recommends zip unzip curl && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . .
# the build needs the GraalJS maven repo in .downloaded-libs (not in git, not in the context): fetch the community edition
RUN scripts/setup/setup.sh --edition community --no-build --sql none
# --build: mvn clean install -DskipTests (stdin is empty, so the "run the tests" question answers no), then stages target/release/jllm-<version>
RUN scripts/release/release.sh --build --out /src/target/release
RUN mv /src/target/release/jllm-*/ /opt/jllm \
 && cd /opt/jllm && ./fetch-graaljs.sh community

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
 && useradd --uid 10001 --create-home --shell /bin/bash jllm \
 && mkdir -p /data /workspace && chown jllm:jllm /data /workspace
COPY --from=build /opt/jllm /opt/jllm
USER jllm
WORKDIR /opt/jllm
