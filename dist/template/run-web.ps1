# Web app on http://localhost:8080. First argument (optional): the configuration, webSafe (default) or unsafe
# (development and testing only). Other arguments are passed on: .\run-web.ps1 [config] --jllm.provider=anthropic --jllm.model=<model>
Set-Location $PSScriptRoot
$rest = @($args)
$cfg = 'webSafe'
if ($rest.Count -gt 0 -and -not "$($rest[0])".StartsWith('-')) { $cfg = "$($rest[0])"; $rest = @($rest | Select-Object -Skip 1) }
if (-not ((Test-Path "configs/$cfg/config/settings.json") -and (Test-Path "configs/$cfg/webauth"))) {
  [Console]::Error.WriteLine("unknown configuration '$cfg' (see configs: webSafe, unsafe)"); exit 1
}
$v = 0; $line = ''; if (Get-Command java -ErrorAction SilentlyContinue) { $line = & java -version 2>&1 | Select-Object -First 1 }
if ("$line" -match 'version "(\d+)') { $v = [int]$Matches[1] }
if ($v -lt 21) { [Console]::Error.WriteLine("Java 21 or newer is required (found: $(if ($v) { $v } else { 'none' }))"); exit 1 }
if ($cfg -eq 'unsafe') {
  [Console]::Error.WriteLine('WARNING: unsafe configuration: local shell with full host access, default passwords. Development and testing only.')
  Write-Host 'Open http://localhost:8080  (admin/admin, poweru/poweru, guest/guest)'
} else {
  Write-Host 'Open http://localhost:8080  (the administrator password is in the startup log, shown once)'
}
if ($cfg -eq 'webSafe' -and -not $env:JLLM_TOKEN_KEY -and -not [Console]::IsInputRedirected) {
  $b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
  $key = [Convert]::ToBase64String($b)
  Write-Host @"

NOTE: JLLM_TOKEN_KEY is not set. webSafe needs it to encrypt the stored OAuth tokens and does not start without it.
A new key was generated for this run only. To keep it, run this once and open a new terminal:

  [Environment]::SetEnvironmentVariable('JLLM_TOKEN_KEY', '$key', 'User')

Without the same key at the next start, the tokens stored in this run cannot be read.
The administrator password is written once to the startup log ("Generated password for administrator"): copy it.

"@
  Read-Host 'Press Enter to start with this key, Ctrl+C to stop' | Out-Null
  $env:JLLM_TOKEN_KEY = $key
}
# GraalJS (run_js) comes from lib-ext, the SQL store from lib-ext/sql, the Redis cluster (jllm.cluster=redis) from
# lib-ext/cluster, through the loader path; an empty lib-ext starts normally
# (MySQL only: .\fetch-sql-driver.ps1 puts its driver into lib-ext, see configs/<name>/application.properties)
& java '-Dloader.path=lib-ext,lib-ext/sql,lib-ext/cluster' -jar jllm-web.jar "--spring.config.additional-location=file:./configs/$cfg/" `
  --jllm.plugin-dir=./plugins "--jllm.config-dir=./configs/$cfg/config" "--jllm.webauth-dir=./configs/$cfg/webauth" "--jllm.chats-dir=./chats/$cfg" @rest
exit $LASTEXITCODE
