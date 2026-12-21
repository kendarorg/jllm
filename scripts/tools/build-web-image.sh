#!/usr/bin/env bash
# Builds the jllm-web container image: package the web jar and the SQL store jars, stage them in target/web-image and
# run docker build with docker/web/Dockerfile. Usage: scripts/tools/build-web-image.sh [image-tag] [--skip-maven]
# Default tag jllm-web:<version>. See docs/enterprise/deployment.md (Container image).
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cd "$root"
tag=""; skip=0
for a in "$@"; do case $a in --skip-maven) skip=1;; *) tag=$a;; esac; done
version=$(sed -n 's:.*<revision>\(.*\)</revision>.*:\1:p' pom.xml | sed -n 1p)
[ -n "$tag" ] || tag="jllm-web:$version"
[ "$skip" = 1 ] || mvn -B -ntp -DskipTests -pl jllm-web,libs/frameworks/jllm-sql-spring-starter,libs/frameworks/jllm-cluster-redis-spring-starter -am package
stage=target/web-image   # nothing is deleted here: run mvn clean (or delete the folder) when dependency versions change
mkdir -p "$stage/lib-ext/sql" "$stage/lib-ext/cluster" "$stage/lib-ext/manifests"
cp "jllm-web/target/jllm-web-$version.jar" "$stage/jllm-web.jar"
sqls="libs/frameworks/jllm-sql-spring-starter/target"
cp "$sqls/jllm-sql-spring-starter-$version.jar" "$sqls"/lib-sql/*.jar "$stage/lib-ext/sql/"
clus="libs/frameworks/jllm-cluster-redis-spring-starter/target"
cp "$clus/jllm-cluster-redis-spring-starter-$version.jar" "$clus"/lib-cluster/*.jar "$stage/lib-ext/cluster/"
cp libs/core/jllm-sql/src/main/resources/db/drivers/postgres.manifest "$stage/lib-ext/manifests/"
docker build -f docker/web/Dockerfile -t "$tag" "$stage"
echo "built $tag"
