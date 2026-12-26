$ErrorActionPreference = 'Stop'
$root = Resolve-Path (Join-Path $PSScriptRoot '../../ASL-Runtime-NG/archive')
$manifest = Get-Content (Join-Path $PSScriptRoot 'inputs.lock.json') -Raw | ConvertFrom-Json
foreach ($item in $manifest.inputs) {
    $path = Join-Path $root $item.path
    if ((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $item.sha256) {
        throw "Input mismatch: $($item.path)"
    }
}
Write-Output "$($manifest.id) $($manifest.version) verified $($manifest.inputs.Count) inputs"
