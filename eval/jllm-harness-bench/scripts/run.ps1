<#
.SYNOPSIS  jllm-harness-bench (skeleton). .\run.ps1 --list   # software-engineering task ids
#>
$ErrorActionPreference = 'Continue'
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) { Write-Host 'ERROR: uv not found' -ForegroundColor Red; exit 1 }
Set-Location (Split-Path -Parent $PSScriptRoot)
uv sync --quiet
if ($LASTEXITCODE) { exit 1 }
uv run jllm-harness-bench @args
exit $LASTEXITCODE
