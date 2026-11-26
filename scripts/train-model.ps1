# Windows entry point: runs scripts/train-model.sh through Git Bash.  Usage: scripts/train-model.ps1 [--force]
$bash = (Get-Command bash -ErrorAction Stop).Source
& $bash "$PSScriptRoot/train-model.sh" @args
exit $LASTEXITCODE
