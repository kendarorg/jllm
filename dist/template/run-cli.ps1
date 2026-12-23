# Terminal chat. First argument (optional): the configuration, cliSafe (default) or unsafe (development and testing only).
# Other arguments are passed on: .\run-cli.ps1 [config] --provider anthropic --model <model> --mode edit
Set-Location $PSScriptRoot
$rest = @($args)
$cfg = 'cliSafe'
if ($rest.Count -gt 0 -and -not "$($rest[0])".StartsWith('-')) { $cfg = "$($rest[0])"; $rest = @($rest | Select-Object -Skip 1) }
if (-not (Test-Path "configs/$cfg/settings.json")) { [Console]::Error.WriteLine("unknown configuration '$cfg' (see configs: cliSafe, unsafe)"); exit 1 }
if ($cfg -eq 'unsafe') { [Console]::Error.WriteLine('WARNING: unsafe configuration: no sandbox, the model can read, change or destroy anything you can. Development and testing only.') }
$v = 0; $line = ''; if (Get-Command java -ErrorAction SilentlyContinue) { $line = & java -version 2>&1 | Select-Object -First 1 }
if ("$line" -match 'version "(\d+)') { $v = [int]$Matches[1] }
if ($v -lt 21) { [Console]::Error.WriteLine("Java 21 or newer is required (found: $(if ($v) { $v } else { 'none' }))"); exit 1 }
$extra = @()
if ($cfg -eq 'cliSafe') { $extra = @('--mode', 'default', '--sandbox', 'docker') }
# GraalJS (run_js) comes from lib-ext; an empty lib-ext starts normally and run_js reports why it is off
$cp = 'jllm-cli.jar' + [IO.Path]::PathSeparator + 'lib-ext/*'
& java -cp $cp org.kendar.llm.cli.Main --plugin-dir ./plugins --settings "./configs/$cfg/settings.json" @extra @rest
exit $LASTEXITCODE
