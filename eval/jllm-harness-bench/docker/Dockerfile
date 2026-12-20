# Harness image `jllm`: JRE + shaded jllm-cli jar. Build context = this folder plus jllm-cli.jar, jre/ (copied in by the runner).
FROM python:3.12-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends bash git ripgrep && rm -rf /var/lib/apt/lists/*
COPY jre/ /opt/jre/
COPY jllm-cli.jar settings.json /opt/jllm/
COPY entrypoint.sh /opt/harness/bin/run
RUN chmod 0755 /opt/harness/bin/run
ENV JAVA_HOME=/opt/jre PATH=/opt/jre/bin:$PATH
USER 1000:1000
ENTRYPOINT ["/opt/harness/bin/run"]
