# Builds the sandbox image for a remote Docker host (the default image plus openssl) and optionally pushes it.
# Usage: scripts\tools\build-sandbox-image.ps1 [IMAGE[:TAG]] [--push]
# Then set sandbox.docker.image=IMAGE (it must be reachable from the Docker host: push it, or build it there).
$ErrorActionPreference = 'Stop'
$image = 'jllm-sandbox'
$push = $false
foreach ($a in $args) {
    if ("$a" -eq '--push') { $push = $true } else { $image = "$a" }
}
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
& docker build -t $image (Join-Path $root 'docker\sandbox')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& docker run --rm --entrypoint sh $image -c 'python --version && command -v openssl && command -v sh'
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
if ($push) {
    & docker push $image
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
Write-Host "Built $image. Set sandbox.docker.image=$image"
