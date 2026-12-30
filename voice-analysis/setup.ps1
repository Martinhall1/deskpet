$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$python = Join-Path $root '.venv\Scripts\python.exe'

if (-not (Test-Path $python)) {
    py -3.10 -m venv (Join-Path $root '.venv')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

& $python -m pip install --upgrade pip
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $python -m pip install torch==2.6.0 torchaudio==2.6.0 --index-url https://download.pytorch.org/whl/cu124
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $python -m pip install -r (Join-Path $root 'requirements.txt')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $python -m pip install -e $root --no-deps
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$env:MODELSCOPE_CACHE = "$HOME\.cache\deskpet-voice\models"
$env:HF_HOME = "$HOME\.cache\deskpet-voice\hf"
& $python -m voice_analysis.cli env
exit $LASTEXITCODE
