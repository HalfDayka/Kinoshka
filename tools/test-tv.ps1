param(
    [ValidateSet("x86_64", "x86")]
    [string]$Abi = "x86_64",
    [int]$Port = 5556,
    [switch]$NoBuild,
    [switch]$ShowWindow
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "D:\Android\Sdk" }
$adb = Join-Path $sdk "platform-tools\adb.exe"
$emulator = Join-Path $sdk "emulator\emulator.exe"
$avd = if ($Abi -eq "x86_64") { "KinoTV64" } else { "Television_4K" }
$serial = "emulator-$Port"

if (-not (Test-Path $adb)) { throw "adb not found: $adb" }
if (-not (Test-Path $emulator)) { throw "emulator not found: $emulator" }

$avds = & $emulator -list-avds
if ($avds -notcontains $avd) {
    throw "AVD '$avd' not found. Create it with: avdmanager create avd -n $avd -k 'system-images;android-36;android-tv;$Abi' -d tv_1080p"
}

$state = (& $adb devices) | Select-String "$serial\s+device"
if (-not $state) {
    Write-Host "Starting $avd on $serial ..."
    $args = @(
        "-avd", $avd,
        "-port", "$Port",
        "-no-audio",
        "-no-boot-anim",
        "-no-snapshot",
        "-gpu", "swiftshader_indirect",
        "-memory", "3072"
    )
    if (-not $ShowWindow) { $args += "-no-window" }
    $log = Join-Path $env:TEMP "kino-tv-$Port.log"
    Start-Process -FilePath $emulator -ArgumentList $args -WorkingDirectory (Split-Path $emulator) `
        -RedirectStandardOutput $log -RedirectStandardError "$log.err" | Out-Null

    $deadline = (Get-Date).AddMinutes(8)
    do {
        Start-Sleep -Seconds 10
        $boot = (& $adb -s $serial shell getprop sys.boot_completed 2>$null)
        Write-Host "  boot=$boot"
    } while ($boot -ne "1" -and (Get-Date) -lt $deadline)
    if ($boot -ne "1") { throw "TV emulator did not boot. Log: $log" }
}
else {
    Write-Host "$serial already online"
}

& $adb -s $serial shell settings put global stay_on_while_plugged_in 3 | Out-Null
& $adb -s $serial shell wm size 1920x1080 | Out-Null
& $adb -s $serial shell wm density 320 | Out-Null

if (-not $NoBuild) {
    $env:GRADLE_USER_HOME = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { "D:\gradle-home" }
    Write-Host "Building debug + androidTest for $Abi ..."
    & (Join-Path $root "gradlew.bat") --project-prop "kino.debugAbi=$Abi" `
        :app:assembleDebug :app:assembleDebugAndroidTest
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }
}

$app = Join-Path $root "app\build\outputs\apk\debug\app-debug.apk"
$test = Join-Path $root "app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk"
Write-Host "Installing APKs ..."
& $adb -s $serial install -r $app | Out-Host
& $adb -s $serial install -r $test | Out-Host

Write-Host "Running TV instrumentation ..."
& $adb -s $serial shell am instrument -w -r `
    hd.kinoshka.app.test/androidx.test.runner.AndroidJUnitRunner
exit $LASTEXITCODE
