# Guided setup: a local browser wizard (127.0.0.1 only) that writes providers, plugins, MCP servers, roles and users, then
# composes the command that starts jllm-web or jllm-cli with GraalJS from lib-ext. Stop it with Ctrl+C.
# SQL stores: SQLite is bundled; the MySQL / PostgreSQL drivers come from lib-ext (setup or fetch-sql-driver.ps1 fill it).
# Arguments are passed on: .\run-setup.ps1 [--no-browser] [--draft-dir DIR]
Set-Location $PSScriptRoot
$v = 0; $line = ''; if (Get-Command java -ErrorAction SilentlyContinue) { $line = & java -version 2>&1 | Select-Object -First 1 }
if ("$line" -match 'version "(\d+)') { $v = [int]$Matches[1] }
if ($v -lt 21) { [Console]::Error.WriteLine("Java 21 or newer is required (found: $(if ($v) { $v } else { 'none' }))"); exit 1 }
$cp = 'jllm-setup.jar' + [IO.Path]::PathSeparator + 'lib-ext/*'
& java -cp $cp org.kendar.llm.setup.SetupMain @args
exit $LASTEXITCODE
