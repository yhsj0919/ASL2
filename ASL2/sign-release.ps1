# 从任意目录运行，先单独执行 Gradle assembleRelease。
# 使用当前 Windows 账户的 DPAPI 保护本机密钥口令。禁止把私钥或口令写入仓库。
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $ErrorActionPreference="Stop"
    $dir=Join-Path $env:USERPROFILE '.android\asl2-release'
    $bt=Join-Path $env:ANDROID_HOME 'build-tools\37.0.0'
    $base='ASL2\app\build\outputs\apk\release'
    $apk="$base\ASL2-release.apk"
    if((Get-Content "$base\output-metadata.json" -Raw |ConvertFrom-Json).applicationId -ne 'dev.asl2'){throw 'package'}
    $secret=Get-Content -LiteralPath "$dir\store.dpapi" -Raw
    $protected=ConvertTo-SecureString $secret.Trim()
    $env:ASL_STORE_PASS=[Net.NetworkCredential]::new('', $protected).Password
    try {
    & "$bt\apksigner.bat" sign --ks "$dir\asl2-release.p12" --ks-key-alias asl2 --ks-pass env:ASL_STORE_PASS --out $apk "$base\app-release-unsigned.apk"
    if($LASTEXITCODE){throw 'sign'}
    }finally{Remove-Item Env:ASL_STORE_PASS}
    & "$bt\apksigner.bat" verify --verbose --print-certs $apk |Select-String 'Verified using v[23] |SHA-256 digest'
    if($LASTEXITCODE){throw 'verify'}
    & "$bt\aapt2.exe" dump badging $apk |Select-String "^package:|^application-label:|^application-debuggable|^launchable-activity:"
    Get-Item $apk|Select-Object Length
    Get-FileHash $apk|Select-Object -ExpandProperty Hash
} finally {
    Pop-Location
}
