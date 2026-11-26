# Windows entry point: drops/recreates the demo DB and reseeds (see scripts/reset-demo.sh). Usage: scripts/reset-demo.ps1 [--yes] [--full]
$bash = (Get-Command bash -ErrorAction Stop).Source
& $bash "$PSScriptRoot/reset-demo.sh" @args
exit $LASTEXITCODE
