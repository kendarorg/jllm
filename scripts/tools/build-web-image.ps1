# Builds the jllm-web container image: package the web jar and the SQL store jars, stage them in target\web-image and
# run docker build with docker\web\Dockerfile. Usage: scripts\tools\build-web-image.ps1 [image-tag] [--skip-maven]
# Default tag jllm-web:<version>. See docs/enterprise/deployment.md (Container image).
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
Set-Location $root
$tag = ''
$skip = $false
foreach ($a in $args) {
    if ("$a" -eq '--skip-maven') { $skip = $true } else { $tag = "$a" }
}
$pom = Get-Content (Join-Path $root 'pom.xml') -Raw
$version = ([regex]::Match($pom, '<revision>(.*?)</revision>')).Groups[1].Value
if (-not $tag) { $tag = "jllm-web:$version" }
if (-not $skip) {
    & mvn -B -ntp -DskipTests -pl 'jllm-web,libs/frameworks/jllm-sql-spring-starter,libs/frameworks/jllm-cluster-redis-spring-starter' -am package
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
$stage = Join-Path $root 'target\web-image'   # nothing is deleted here: run mvn clean (or delete the folder) when dependency versions change
foreach ($d in 'lib-ext\sql', 'lib-ext\cluster', 'lib-ext\manifests') { New-Item -ItemType Directory -Force (Join-Path $stage $d) | Out-Null }
Copy-Item (Join-Path $root "jllm-web\target\jllm-web-$version.jar") (Join-Path $stage 'jllm-web.jar') -Force
$sqls = Join-Path $root 'libs\frameworks\jllm-sql-spring-starter\target'
Copy-Item (Join-Path $sqls "jllm-sql-spring-starter-$version.jar") (Join-Path $stage 'lib-ext\sql') -Force
Copy-Item (Join-Path $sqls 'lib-sql\*.jar') (Join-Path $stage 'lib-ext\sql') -Force
$clus = Join-Path $root 'libs\frameworks\jllm-cluster-redis-spring-starter\target'
Copy-Item (Join-Path $clus "jllm-cluster-redis-spring-starter-$version.jar") (Join-Path $stage 'lib-ext\cluster') -Force
Copy-Item (Join-Path $clus 'lib-cluster\*.jar') (Join-Path $stage 'lib-ext\cluster') -Force
Copy-Item (Join-Path $root 'libs\core\jllm-sql\src\main\resources\db\drivers\postgres.manifest') (Join-Path $stage 'lib-ext\manifests') -Force
& docker build -f (Join-Path $root 'docker\web\Dockerfile') -t $tag $stage
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "built $tag"
