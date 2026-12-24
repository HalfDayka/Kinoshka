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

    $isPrerelease = $versionName -match '(?i)-(alpha|beta|rc)(?:[.\-]|$|\d)'
    $channel = if ($isPrerelease) { "prerelease" } else { "stable" }
    $repo = if ($env:KINO_GITHUB_REPO) { $env:KINO_GITHUB_REPO.Trim() } else { "HalfDayka/Kinoshka" }
    if (-not $repo) { $repo = "HalfDayka/Kinoshka" }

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
        Write-Host "== Release APK =="
        & .\gradlew.bat ":app:assembleRelease" @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Release APK build failed" }

        Write-Host "== Release MSI (desktop version $versionName) =="
        & .\gradlew.bat ":desktopApp:packageMsi" @gradleArgs "-Pkino.desktop.version=$versionName"
        if ($LASTEXITCODE -ne 0) { throw "Release MSI build failed" }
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

    if ($NotesPath) {
        if (-not (Test-Path -LiteralPath $NotesPath)) {
            throw "Release notes file not found: $NotesPath"
        }
        $notesFile = (Resolve-Path -LiteralPath $NotesPath).Path
    } else {
        $notesFile = Join-Path $dist "release-notes.md"
        if (-not (Test-Path -LiteralPath $notesFile)) {
            "Киношка $versionName`n`n- " | Set-Content -Path $notesFile -Encoding UTF8
            Write-Warning "No notes supplied; wrote a stub to $notesFile. Edit it and re-run with -SkipBuild -SkipTests."
        }
    }

    Write-Host ""
    Write-Host "Artifacts: $dist"
    Get-FileHash -Algorithm SHA256 $apk, $msi | Format-Table -AutoSize

    if ($Publish) {
        $gh = Get-Command gh -ErrorAction SilentlyContinue
        if (-not $gh) {
            throw "GitHub CLI (gh) is not installed or not on PATH. Install it from https://cli.github.com/ and run 'gh auth login'."
        }

        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & gh auth status 2>$null | Out-Null
        $authExit = $LASTEXITCODE
        $targetRaw = & git rev-parse --verify HEAD 2>$null | Select-Object -First 1
        $gitExit = $LASTEXITCODE
        $ErrorActionPreference = $prevEap
        if ($authExit -ne 0) {
            throw "GitHub CLI (gh) is not authenticated. Run 'gh auth login' first."
        }
        if ($gitExit -ne 0 -or -not $targetRaw) {
            throw "Could not resolve current git HEAD (git rev-parse HEAD failed)"
        }
        $target = $targetRaw.Trim()

        $ghArgs = @(
            "release", "create", $versionName, $apk, $msi,
            "--repo", $repo,
            "--target", $target,
            "--title", $versionName,
            "--notes-file", $notesFile
        )
        if ($isPrerelease) { $ghArgs += "--prerelease" }

        Write-Host "== GitHub Release =="
        Write-Host "Repository: $repo; tag: $versionName; target: $target; channel: $channel"
        & gh @ghArgs
        if ($LASTEXITCODE -ne 0) {
            throw "gh release create failed for $versionName in $repo. Check that the release/tag does not already exist and that gh has write access."
        }
        Write-Host "Published $versionName ($versionCode) to GitHub Releases: https://github.com/$repo/releases/tag/$versionName"
    } else {
        Write-Host "Dry run: pass -Publish to create a GitHub Release '$versionName' ($channel) in $repo with assets $apkName and $msiName."
        Write-Host "Release notes: $notesFile"
    }
}
finally {
    Pop-Location
}
