param(
    [Parameter(Mandatory = $true)][string]$WatchAddress,
    [string]$PairingAddress,
    [string]$AdbPath,
    [string]$ApkPath
)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path -Parent $PSScriptRoot
if ($WatchAddress -notmatch '^[a-zA-Z0-9.:-]+:[0-9]{1,5}$') {
    throw 'WatchAddress must be the IP address and connection port shown in Wireless debugging on the watch.'
}
if (-not $AdbPath) {
    $candidates = @((Join-Path $projectDirectory '.tooling/android-sdk/platform-tools/adb.exe'))
    if ($env:ANDROID_HOME) { $candidates += Join-Path $env:ANDROID_HOME 'platform-tools/adb.exe' }
    if ($env:ANDROID_SDK_ROOT) { $candidates += Join-Path $env:ANDROID_SDK_ROOT 'platform-tools/adb.exe' }
    $installedAdb = Get-Command adb -ErrorAction SilentlyContinue
    if ($installedAdb) { $candidates += $installedAdb.Source }
    $AdbPath = $candidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
}
if (-not $AdbPath -or -not (Test-Path -LiteralPath $AdbPath)) {
    throw 'Install official Android SDK Platform-Tools and supply -AdbPath, or set ANDROID_HOME.'
}
if (-not $ApkPath) {
    $ApkPath = Join-Path $projectDirectory 'dist/WatchAI-watch.apk'
    if (-not (Test-Path -LiteralPath $ApkPath)) { $ApkPath = Join-Path $projectDirectory 'wear/build/outputs/apk/debug/wear-debug.apk' }
}
if (-not (Test-Path -LiteralPath $ApkPath)) { throw 'Watch APK not found. Build :wear:assembleDebug or download WatchAI-watch.apk.' }
if ($PairingAddress) {
    if ($PairingAddress -notmatch '^[a-zA-Z0-9.:-]+:[0-9]{1,5}$') { throw 'Invalid pairing IP:port.' }
    Write-Host 'Enter the pairing code displayed by the watch when adb asks. The pairing and connection ports usually differ.'
    & $AdbPath pair $PairingAddress
    if ($LASTEXITCODE -ne 0) { throw 'Pairing failed. Check the pairing code and pairing port displayed on the watch.' }
}
& $AdbPath connect $WatchAddress
if ($LASTEXITCODE -ne 0) { throw 'Cannot connect to the watch. Check its Wi-Fi, IP and connection port.' }
$features = & $AdbPath -s $WatchAddress shell pm list features
if ($LASTEXITCODE -ne 0 -or -not ($features -match '^feature:android.hardware.type.watch\s*$')) {
    throw 'The selected device is not a Wear OS watch. Installation was not attempted.'
}
& $AdbPath -s $WatchAddress install -r $ApkPath
if ($LASTEXITCODE -ne 0) { throw 'Watch installation failed. Use APKs from the same build; a signature mismatch requires a deliberate reinstall.' }
& $AdbPath -s $WatchAddress shell am start -n 'com.watchai.app/com.watchai.wear.MainActivity'
if ($LASTEXITCODE -ne 0) { throw 'Installed. Open Watch AI from the watch app list.' }
& $AdbPath disconnect $WatchAddress
Write-Host 'Installed. Disable ADB/Wireless debugging on the watch now. Daily transfer uses Google Play services; no ADB is required.'
