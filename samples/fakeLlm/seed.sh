#!/bin/sh
# Creates the demo roles and users of the sample (every password: password123). Idempotent. Runs in the "seed" service
# after the web is healthy: logs in as admin, changes the admin password, then sets the roles and users through the admin API.
set -eu
BASE=${BASE:-http://web:8080}
PW=password123
JAR=/tmp/cookies
J='Content-Type: application/json'

if ! curl -fsS -c "$JAR" -H "$J" -d "{\"id\":\"admin\",\"password\":\"$PW\"}" "$BASE/api/login" >/dev/null 2>&1; then
  curl -fsS -c "$JAR" -H "$J" -d '{"id":"admin","password":"admin"}' "$BASE/api/login" >/dev/null
  curl -fsS -b "$JAR" -H "$J" -d "{\"current\":\"admin\",\"next\":\"$PW\"}" "$BASE/api/me/password" >/dev/null
  echo "admin password set"
fi

put_role() { # name json
  code=$(curl -sS -o /dev/null -w '%{http_code}' -b "$JAR" -X PUT -H "$J" -d "$2" "$BASE/api/admin/roles/$1")
  if [ "$code" = 404 ]; then
    code=$(curl -sS -o /dev/null -w '%{http_code}' -b "$JAR" -X POST -H "$J" \
      -d "$(printf '%s' "$2" | sed "s/^{/{\"name\":\"$1\",/")" "$BASE/api/admin/roles")
  fi
  case $code in 2??) echo "role $1 ok";; *) echo "role $1 failed: HTTP $code" >&2; exit 1;; esac
}

# No docker anywhere: roles have no sandbox (default none), so the only cage is the JavaScript sandbox of run_js.
put_role poweru   '{"tools":["*"],"approval":"ask","readOnly":false,"toolPermissions":{"bash":"deny"}}'
put_role operator '{"tools":["*"],"approval":"off","readOnly":false,"toolPermissions":{"bash":"deny"}}'
put_role reader   '{"tools":["run_js","web_search","wikipedia_search","web_fetch"],"approval":"off","readOnly":true}'
put_role guest    '{"tools":["run_js"],"approval":"ask","readOnly":false}'
put_role admin    '{"approval":"ask"}'

for u in poweru:poweru operator:operator reader:reader guest:guest; do
  id=${u%%:*}; role=${u#*:}
  code=$(curl -sS -o /dev/null -w '%{http_code}' -b "$JAR" -H "$J" -d "{\"id\":\"$id\",\"name\":\"$id\",\"role\":\"$role\",\"password\":\"$PW\"}" "$BASE/api/admin/users")
  if [ "$code" = 409 ]; then
    code=$(curl -sS -o /dev/null -w '%{http_code}' -b "$JAR" -H "$J" -d "{\"password\":\"$PW\"}" "$BASE/api/admin/users/$id/password")
  fi
  case $code in 2??) echo "user $id ok";; *) echo "user $id failed: HTTP $code" >&2; exit 1;; esac
done
echo "done: admin, poweru, operator, reader, guest, all with password $PW"
