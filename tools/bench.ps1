<#
.SYNOPSIS
    Runs the distribution-level combat benchmark and writes one TSV per build.

.DESCRIPTION
    Copies bench/scenarios.tsv and bench/decks.tsv next to the mod's settings, asks the game to run
    the bench (fixed node cap, one search per scenario), then leaves the result at
    %USERPROFILE%\spire-pilot\bench\<Tag>.tsv.

    This measures, it does not assert. Compare two results with tools/bench_compare.py.

.PARAMETER Tag
    Result name; use a version or a date, e.g. 1.7.13.

.PARAMETER Nodes
    Node cap per scenario. 0 means the time budget is the only stop (not recommended: not paired).

.PARAMETER Limit
    Run only the first N scenarios (a smoke test); 0 runs the whole list.

.EXAMPLE
    powershell -NoProfile -File tools\bench.ps1 -Tag 1.7.13
#>
param(
    [string]$Tag = 'bench',
    [string]$Kind = 'score',
    [int]$Nodes = 30000,
    [int]$Beam = 24,
    [int]$Layers = 96,
    [int]$From = 0,
    [int]$Step = 1,
    [int]$Limit = 0,
    [int]$K = 4,
    [long]$BudgetMs = 600000,
    [int]$TimeoutSeconds = 1200,
    [string]$GameDir = 'D:\Steam\steamapps\common\SlayTheSpire',
    [string]$WorkshopDir = 'D:\Steam\steamapps\workshop\content\646570'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$homeDir = Join-Path $env:USERPROFILE 'spire-pilot'
New-Item -ItemType Directory -Force -Path $homeDir | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $homeDir 'bench') | Out-Null

foreach ($name in @('scenarios.tsv', 'decks.tsv')) {
    $src = Join-Path $root "bench\$name"
    if (-not (Test-Path -LiteralPath $src)) { throw "missing bench file: $src" }
    Copy-Item -LiteralPath $src -Destination (Join-Path $homeDir "bench-$name") -Force
}

$mode = 'bench:kind=' + $Kind + ':tag=' + $Tag + ':nodes=' + $Nodes + ':beam=' + $Beam `
    + ':layers=' + $Layers + ':from=' + $From + ':step=' + $Step + ':limit=' + $Limit `
    + ':k=' + $K + ':budgetMs=' + $BudgetMs
Write-Host ("bench     : kind=$Kind tag=$Tag nodes=$Nodes beam=$Beam layers=$Layers from=$From step=$Step limit=$Limit k=$K")
Write-Host ("scenarios : " + (Join-Path $homeDir 'bench-scenarios.tsv'))
Write-Host ("mode      : $mode")

& powershell.exe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'run.ps1') `
    -Mode $mode -TimeoutSeconds $TimeoutSeconds -GameDir $GameDir -WorkshopDir $WorkshopDir
$code = $LASTEXITCODE

$outName = if ($Kind -eq 'audit') { "$Tag-audit.tsv" } else { "$Tag.tsv" }
$out = Join-Path $homeDir "bench\$outName"
if (Test-Path -LiteralPath $out) {
    $lines = (Get-Content -LiteralPath $out).Count - 1
    Write-Host ("result    : " + $out + " (" + $lines + " row(s))")
    if ($Kind -ne 'audit') {
        Write-Host ("compare   : python tools\bench_compare.py " + $Tag + " <other-tag>")
    }
} else {
    Write-Host ("result    : MISSING " + $out)
    if ($code -eq 0) { $code = 6 }
}
exit $code
