param(
    [switch]$SkipTests,
    [switch]$SkipBuild,
    [switch]$Publish,
    [string]$NotesPath = ""
)

function Resolve-NewestArtifact {
    param(
        [string[]]$Candidates,
        [string]$Label
    )
    $selected = $null
    foreach ($candidate in $Candidates) {
        if (Test-Path -LiteralPath $candidate) {
            $item = Get-Item -LiteralPath $candidate
            if ($null -eq $selected -or $item.LastWriteTimeUtc -gt $selected.LastWriteTimeUtc) {
                $selected = $item
            }
        }
    }
    if ($null -eq $selected) {
        throw ("Missing $Label. Searched:`n  " + ($Candidates -join "`n  "))
    }
    return $selected
}

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    $appGradle = Get-Content "app\build.gradle.kts" -Raw
    $versionName = [regex]::Match($appGradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
    $versionCode = [regex]::Match($appGradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value
    $desktopGradle = Get-Content "desktopApp\build.gradle.kts" -Raw
    $msiVersion = [regex]::Match($desktopGradle, 'packageVersion\s*=\s*"([^"]+)"').Groups[1].Value
    if (-not $versionName -or -not $versionCode -or -not $msiVersion) {
        throw "Could not read versionName/versionCode/packageVersion from Gradle files"
    }

    $dist = Join-Path $root "dist\$versionName"
    New-Item -ItemType Directory -Force -Path $dist | Out-Null
    $gradleArgs = @("--console=plain")
    $init = "C:\Temp\opencode\kino-alt-build.gradle"
    if (Test-Path $init) { $gradleArgs += @("--init-script", $init) }

    if (-not $SkipTests) {
        Write-Host "== Unit tests =="
        & .\gradlew.bat ":app:testDebugUnitTest" ":desktopApp:test" @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Unit tests failed" }
    }

    $apkCandidates = @(
        (Join-Path $root ".tmp-build\app\outputs\apk\release\app-release.apk"),
        (Join-Path $root "app\build\outputs\apk\release\app-release.apk")
    )
    $msiCandidates = @(
        (Join-Path $root ".tmp-build\desktopApp\compose\binaries\main\msi\Kinoshka-$msiVersion.msi"),
        (Join-Path $root "desktopApp\build\compose\binaries\main\msi\Kinoshka-$msiVersion.msi")
    )

    if (-not $SkipBuild) {
        Write-Host "== Release APK + MSI =="
        & .\gradlew.bat ":app:assembleRelease" ":desktopApp:packageMsi" @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Release build failed" }
    }
    $apkItem = Resolve-NewestArtifact -Candidates $apkCandidates -Label "release APK"
    $msiItem = Resolve-NewestArtifact -Candidates $msiCandidates -Label "release MSI"
    $apkSource = $apkItem.FullName
    $msiSource = $msiItem.FullName

    $apkName = "kinoshka-v$versionName.apk"
    $msiName = "Kinoshka-$versionName.msi"
    $apk = Join-Path $dist $apkName
    $msi = Join-Path $dist $msiName
    Copy-Item -LiteralPath $apkSource -Destination $apk -Force
    Copy-Item -LiteralPath $msiSource -Destination $msi -Force

    $manifestUrl = if ($env:KINO_UPDATE_MANIFEST_URL) {
        $env:KINO_UPDATE_MANIFEST_URL
    } else {
        "https://kinoshka.tw1.su/kinoshka/updates.json"
    }
    $currentManifest = Join-Path $dist "updates-current.json"
    & curl.exe -sL --max-time 30 "$manifestUrl`?ts=$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds())" -o $currentManifest
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $currentManifest)) {
        throw "Could not download current updates.json"
    }

    if (-not $NotesPath) {
        $NotesPath = Join-Path $dist "release-notes.md"
        if (-not (Test-Path $NotesPath)) {
            "Киношка $versionName`n`n- " | Set-Content -Path $NotesPath -Encoding UTF8
            Write-Warning "No notes supplied; wrote a stub to $NotesPath. Edit it and re-run with -SkipBuild -SkipTests."
        }
    }
    $updates = Join-Path $dist "updates.json"
    & python (Join-Path $PSScriptRoot "publish_update.py") `
        --version $versionName `
        --apk $apk `
        --msi $msi `
        --notes $NotesPath `
        --manifest $currentManifest `
        --out $updates
    if ($LASTEXITCODE -ne 0) { throw "publish_update.py failed" }

    Write-Host ""
    Write-Host "Artifacts: $dist"
    Get-FileHash -Algorithm SHA256 $apk, $msi | Format-Table -AutoSize

    if ($Publish) {
        $hostName = $env:KINO_UPDATE_HOST
        $key = $env:KINO_UPDATE_KEY
        $remoteDir = $env:KINO_UPDATE_DIR
        if (-not $hostName -or -not $key -or -not $remoteDir) {
            throw "Set KINO_UPDATE_HOST, KINO_UPDATE_KEY and KINO_UPDATE_DIR to publish"
        }
        foreach ($file in @($apk, $msi, $updates)) {
            & scp -i $key -o BatchMode=yes -o StrictHostKeyChecking=no $file "${hostName}:$remoteDir/"
            if ($LASTEXITCODE -ne 0) { throw "scp failed for $file" }
        }
        Write-Host "Published $versionName ($versionCode) to $hostName`:$remoteDir"
    } else {
        Write-Host "Dry run: pass -Publish to upload APK/MSI/updates.json."
    }
}
finally {
    Pop-Location
}
