#!/bin/sh
# Interactive terminal agent on the fake model, working on /workspace (a volume).
cd /workspace
exec java -cp "/opt/jllm/jllm-cli.jar:/opt/jllm/lib-ext/*" org.kendar.llm.cli.Main \
  --plugin-dir /opt/jllm/plugins --settings /config/cli-settings.json \
  --provider fake --model echo --workdir /workspace --mode default --resume no --trust-project "$@"
