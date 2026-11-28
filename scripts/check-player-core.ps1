param()

# Player-core ownership guard.
# These files are owned by MPVox and consumed from app.mpvox:player-core. A copy
# inside Kinoshka silently forks the player and misses later MPVox fixes.
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    $forbidden = @(
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/MpvOptionSetup.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/CorePlayerActivity.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/BaseMediaPlaybackService.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/CoreMediaPlaybackServiceHost.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/CorePlayerViewModel.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/PlayerObserver.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/PlayerObserverHost.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/utils/media/HttpUtils.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/MPVView.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/PlayerView.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/RustMpvView.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/MPVPipHelper.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/TrackSelector.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/ui/player/PlayerEnums.kt",
        "app/src/main/java/app/marlboroadvance/mpvex/domain/anime4k/Anime4KManager.kt",
        "app/src/main/java/hd/kinoshka/app/util/TvDevices.kt",
        "app/src/main/assets/shaders",
        "app/src/main/res/layout/player_layout.xml"
    )

    $found = $forbidden | Where-Object { Test-Path $_ }
    if ($found) {
        throw ("player-core files must not be copied into Kinoshka:`n  " + ($found -join "`n  "))
    }
    Write-Host "OK: player-core is consumed from MPVox, no local copies."
}
finally {
    Pop-Location
}
