#!/bin/sh
# Runs once, on the first start of an empty data volume. Creates the databases of the optional profiles when their
# password is set in the environment. Not run again: to add one later, create it by hand (docs/enterprise/deployment.md).
set -eu
mk() { # $1 = name, $2 = password
  [ -n "$2" ] || return 0
  psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<SQL
CREATE ROLE $1 LOGIN PASSWORD '$2';
CREATE DATABASE $1 OWNER $1;
SQL
}
mk litellm "${LITELLM_DB_PASSWORD:-}"
mk keycloak "${KEYCLOAK_DB_PASSWORD:-}"
