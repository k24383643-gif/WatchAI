param([switch]$SkipTests)
$ErrorActionPreference = 'Stop'
$projectDirectory = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $projectDirectory
try {
    if (-not $env:JAVA_HOME) {
        $localJdk = Join-Path $projectDirectory '.tooling/java/jdk-17.0.18+8'
        if (Test-Path -LiteralPath (Join-Path $localJdk 'bin/java.exe')) { $env:JAVA_HOME = $localJdk }
    }
    if (-not $env:JAVA_HOME) {
        throw 'Set JAVA_HOME to JDK 17, or open the project in Android Studio and select JDK 17 for Gradle.'
    }
    $tasks = @(':app:assembleDebug', ':wear:assembleDebug', ':app:assembleDebugAndroidTest', ':app:lintDebug', ':wear:lintDebug')
    if (-not $SkipTests) { $tasks += @(':app:testDebugUnitTest', ':wear:testDebugUnitTest', ':protocol:test') }
    & ./gradlew.bat @tasks --console=plain
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
    Write-Host 'APK: app/build/outputs/apk/debug/app-debug.apk'
    Write-Host 'Watch APK: wear/build/outputs/apk/debug/wear-debug.apk'
} finally { Pop-Location }
