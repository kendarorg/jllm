#!/bin/sh
# Imports config/web once into the SQL store (plugin settings live in the database with jllm.store=sql), then runs the web app.
set -e
cd /opt/jllm
set -- --spring.config.additional-location=file:/config/ --jllm.plugin-dir=/opt/jllm/plugins --jllm.config-dir=/config/web "$@"
if [ ! -f /data/.config-imported ]; then
  java -Dloader.path=lib-ext,lib-ext/sql -jar jllm-web.jar "$@" --import-config /config/web
  touch /data/.config-imported
fi
exec java -Dloader.path=lib-ext,lib-ext/sql -jar jllm-web.jar "$@"
