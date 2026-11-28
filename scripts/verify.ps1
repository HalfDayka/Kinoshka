param(
    [switch]$SkipTests,
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    $gradleArgs = @("--console=plain")
    $init = "C:\Temp\opencode\kino-alt-build.gradle"
    if (Test-Path $init) {
        $gradleArgs += @("--init-script", $init)
    }

    & (Join-Path $PSScriptRoot "check-player-core.ps1")
    if ($LASTEXITCODE -ne 0) { throw "player-core ownership check failed" }

    if (-not $SkipTests) {
        Write-Host "== Unit tests =="
        & .\gradlew.bat ":app:testDebugUnitTest" ":desktopApp:test" @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Unit tests failed" }
    }

    if (-not $SkipBuild) {
        Write-Host "== Debug APK =="
        & .\gradlew.bat ":app:assembleDebug" "-Pkino.debugAbi=arm64-v8a" "-Pkino.rust.skip=false" @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Debug build failed" }
        $apk = Join-Path $root ".tmp-build\app\outputs\apk\debug\app-debug.apk"
        if (Test-Path $apk) {
            $item = Get-Item $apk
            Write-Host ("APK: {0} ({1:N0} bytes)" -f $item.FullName, $item.Length)
        }
    }

    Write-Host "OK"
}
finally {
    Pop-Location
}
