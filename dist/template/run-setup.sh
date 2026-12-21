#!/usr/bin/env bash
# Guided setup: a local browser wizard (127.0.0.1 only) that writes providers, plugins, MCP servers, roles and users, then
# composes the command that starts jllm-web or jllm-cli with GraalJS from lib-ext. Stop it with Ctrl+C.
# SQL stores: SQLite is bundled; the MySQL / PostgreSQL drivers come from lib-ext (setup or fetch-sql-driver.sh fill it).
# Arguments are passed on: ./run-setup.sh [--no-browser] [--draft-dir DIR]
cd "$(dirname "$0")" || exit 1
v=$(java -version 2>&1 | sed -n '1s/[^"]*"\([0-9]*\).*/\1/p')
[ "${v:-0}" -ge 21 ] || { echo "Java 21 or newer is required (found: ${v:-none})" >&2; exit 1; }
exec java -cp "jllm-setup.jar:lib-ext/*" org.kendar.llm.setup.SetupMain "$@"
