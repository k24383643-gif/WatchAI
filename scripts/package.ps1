param([string]$ProjectRoot = (Split-Path -Parent $PSScriptRoot))
$ErrorActionPreference = 'Stop'
$ProjectRoot = (Resolve-Path -LiteralPath $ProjectRoot).Path
$distribution = Join-Path $ProjectRoot 'dist'
$metadata = Get-Content -LiteralPath (Join-Path $ProjectRoot 'app/build/outputs/apk/debug/output-metadata.json') -Raw | ConvertFrom-Json
$phoneVersion = $metadata.elements[0].versionName
if ($phoneVersion -notmatch '^\d+\.\d+\.\d+$') { throw 'Cannot determine the phone APK version from build metadata' }
$verification = Join-Path $distribution "verification/$phoneVersion"
New-Item -ItemType Directory -Force -Path $distribution, $verification | Out-Null

$artifacts = @{
    'app/build/outputs/apk/debug/app-debug.apk' = 'WatchAI-debug.apk'
    'wear/build/outputs/apk/debug/wear-debug.apk' = 'WatchAI-watch.apk'
    'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk' = 'WatchAI-androidTest.apk'
}
foreach ($entry in $artifacts.GetEnumerator()) {
    $inputFile = Join-Path $ProjectRoot $entry.Key
    if (!(Test-Path -LiteralPath $inputFile -PathType Leaf)) { throw "Build artifact missing: $inputFile" }
    Copy-Item -LiteralPath $inputFile -Destination (Join-Path $distribution $entry.Value) -Force
}

$summary = @()
foreach ($module in @('app', 'wear', 'protocol')) {
    $testTask = if ($module -eq 'protocol') { 'test' } else { 'testDebugUnitTest' }
    $resultsPath = Join-Path $ProjectRoot "$module/build/test-results/$testTask"
    $reportsPath = Join-Path $ProjectRoot "$module/build/reports/tests/$testTask"
    $targetResults = Join-Path $verification "unit-results/$module"
    $targetReports = Join-Path $verification "unit-report/$module"
    New-Item -ItemType Directory -Force -Path $targetResults, $targetReports | Out-Null
    $results = @(Get-ChildItem -LiteralPath $resultsPath -Filter 'TEST-*.xml' -File)
    if ($results.Count -eq 0) { throw "No test results: $module" }
    foreach ($resultFile in $results) {
        [xml]$result = Get-Content -LiteralPath $resultFile.FullName
        $suite = $result.testsuite
        if ([int]$suite.failures -gt 0 -or [int]$suite.errors -gt 0) { throw "Failing suite: $($suite.name)" }
        $summary += [pscustomobject]@{ module=$module; suite=$suite.name; tests=[int]$suite.tests; failures=[int]$suite.failures; errors=[int]$suite.errors; skipped=[int]$suite.skipped }
        Copy-Item -LiteralPath $resultFile.FullName -Destination $targetResults -Force
    }
    Copy-Item -Path (Join-Path $reportsPath '*') -Destination $targetReports -Recurse -Force
}
$summary | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $verification 'unit-summary.json') -Encoding utf8
foreach ($module in @('app', 'wear')) {
    Copy-Item -LiteralPath (Join-Path $ProjectRoot "$module/build/reports/lint-results-debug.html") -Destination (Join-Path $verification "$module-lint.html") -Force
    Copy-Item -LiteralPath (Join-Path $ProjectRoot "$module/build/reports/lint-results-debug.xml") -Destination (Join-Path $verification "$module-lint.xml") -Force
}
Copy-Item -LiteralPath (Join-Path $ProjectRoot 'README.md') -Destination $distribution -Force
New-Item -ItemType Directory -Path (Join-Path $distribution 'docs') -Force | Out-Null
Copy-Item -Path (Join-Path $ProjectRoot 'docs/*') -Destination (Join-Path $distribution 'docs') -Force
Copy-Item -LiteralPath (Join-Path $ProjectRoot 'docs/VERIFICATION.md') -Destination $distribution -Force

# Explicit source roots exclude SDKs, caches, device photos, API keys and local build paths.
$sourceRoots = @('app/src', 'app/schemas', 'wear/src', 'protocol/src', 'gradle', 'scripts', 'docs')
$sourceFiles = @('README.md', '.gitignore', 'settings.gradle.kts', 'build.gradle.kts', 'gradle.properties', 'gradlew', 'gradlew.bat', 'app/build.gradle.kts', 'app/proguard-rules.pro', 'wear/build.gradle.kts', 'protocol/build.gradle.kts')
foreach ($sourceRoot in $sourceRoots) {
    $rootPath = Join-Path $ProjectRoot $sourceRoot
    if (Test-Path -LiteralPath $rootPath) {
        $sourceFiles += Get-ChildItem -LiteralPath $rootPath -Recurse -File | ForEach-Object {
            $_.FullName.Substring($ProjectRoot.Length + 1).Replace('\', '/')
        }
    }
}
$sourceFiles = $sourceFiles | Sort-Object -Unique
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zipPath = Join-Path $distribution 'WatchAI-source.zip'
$zipStream = [System.IO.File]::Open($zipPath, [System.IO.FileMode]::Create)
try {
    $archive = New-Object System.IO.Compression.ZipArchive($zipStream, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($relative in $sourceFiles) {
            if ($relative -match '(^|/)(\.env[^/]*|local\.properties|build|\.tooling|dist)(/|$)' -or $relative -match '\.(jks|keystore|pem)$') { throw "Unexpected source path: $relative" }
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive, (Join-Path $ProjectRoot $relative), $relative, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
        }
    } finally { $archive.Dispose() }
} finally { $zipStream.Dispose() }

Get-ChildItem -LiteralPath $distribution -File | Where-Object Extension -in @('.apk', '.zip') | ForEach-Object {
    [pscustomobject]@{ File=$_.Name; Bytes=$_.Length; SHA256=(Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash }
} | Format-Table -AutoSize
$summary | Measure-Object -Property tests -Sum | Select-Object @{Name='UnitTests'; Expression={$_.Sum}}
