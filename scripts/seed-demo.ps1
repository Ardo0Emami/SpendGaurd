# Windows entry point: idempotent demo seed (see scripts/seed-demo.sh). Usage: scripts/seed-demo.ps1 [--base http://localhost:8080]
$py = (Get-Command python -ErrorAction Stop).Source
& $py "$PSScriptRoot/seed_demo.py" @args
exit $LASTEXITCODE
