param(
    [Parameter(Mandatory = $true)]
    [string] $ModsDirectory,
    [string] $IntegrationCommand
)

$ErrorActionPreference = 'Stop'
$required = @(
    @{ Key = 'graphicslib'; Pattern = 'GraphicsLib'; Required = $true },
    @{ Key = 'fast-rendering'; Pattern = 'Fast Rendering'; Required = $false },
    @{ Key = 'vram-optimizer'; Pattern = 'VramOptimizer|VRAM Optimizer'; Required = $false },
    @{ Key = 'prepatcher'; Pattern = 'Prepatcher'; Required = $false }
)

$installed = @{}
Get-ChildItem -LiteralPath $ModsDirectory -Directory | ForEach-Object {
    $info = Join-Path $_.FullName 'mod_info.json'
    if (Test-Path -LiteralPath $info) {
        $raw = Get-Content -LiteralPath $info -Raw
        foreach ($mod in $required) {
            if ($_.Name -match $mod.Pattern -or $raw -match $mod.Pattern) {
                $version = if ($raw -match '"version"\s*:\s*"([^"]*)"') { $Matches[1] } else { 'unknown' }
                $installed[$mod.Key] = @{ Path = $_.FullName; Version = $version }
            }
        }
    }
}

$combinations = @(
    @('graphicslib'),
    @('graphicslib', 'fast-rendering'),
    @('graphicslib', 'vram-optimizer'),
    @('graphicslib', 'prepatcher'),
    @('graphicslib', 'fast-rendering', 'vram-optimizer', 'prepatcher')
)

$results = foreach ($combination in $combinations) {
    $missing = @($combination | Where-Object { -not $installed.ContainsKey($_) })
    $versions = @{}
    foreach ($key in $combination) {
        if ($installed.ContainsKey($key)) { $versions[$key] = $installed[$key].Version }
    }
    if ($missing.Count -gt 0) {
        [pscustomobject]@{ combination = $combination -join '+'; status = 'SKIPPED'
            reason = "Unavailable: $($missing -join ', ')"; versions = $versions }
        continue
    }
    if (-not $IntegrationCommand) {
        [pscustomobject]@{ combination = $combination -join '+'; status = 'NOT_RUN'
            reason = 'No -IntegrationCommand supplied'; versions = $versions }
        continue
    }
    $env:GRAPHICSLIB_TEST_MODS = $combination -join ','
    & $IntegrationCommand
    if ($LASTEXITCODE -ne 0) { throw "Integration command failed for $($combination -join '+')" }
    [pscustomobject]@{ combination = $combination -join '+'; status = 'PASS'
        reason = ''; versions = $versions }
}

New-Item -ItemType Directory -Force -Path 'build\compatibility' | Out-Null
$results | ConvertTo-Json -Depth 5 | Set-Content 'build\compatibility\matrix-results.json'
$results | Format-Table -AutoSize
