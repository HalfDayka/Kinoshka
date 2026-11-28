pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        // Fallback mirrors: mavenCentral/gradlePluginPortal answer 403 through this
        // machine's network, so anything not already cached must come from a mirror.
        // Aliyun intermittently 502s here — tencent/huawei are the reliable ones.
        maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenLocal()
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
        maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
    }
}

rootProject.name = "Kino"
include(":app")
include(":shared")
include(":desktopApp")
include(":macrobenchmark")
include(":adminApp")

// Build the shared player modules directly from the sibling MPVox checkout.
// This keeps Kinoshka in sync with MPVox without a manual publish step.
// When the checkout is absent, Gradle falls back to app.mpvox:* from mavenLocal.
// Set -Pkino.useMpvoxCheckout=false for a reproducible release build that uses
// the published mavenLocal artifacts instead of the working tree.
val useMpvoxCheckout =
    (providers.gradleProperty("kino.useMpvoxCheckout").orNull ?: "true").toBoolean()
val mpvoxCheckoutPath =
    providers.gradleProperty("kino.mpvoxCheckout").orNull
        ?: System.getenv("MPVOX_CHECKOUT")
        ?: "../MPVox"
val mpvoxCheckout = file(mpvoxCheckoutPath)
if (useMpvoxCheckout && mpvoxCheckout.isDirectory) {
    includeBuild(mpvoxCheckout) {
        dependencySubstitution {
            substitute(module("app.mpvox:mpv-engine")).using(project(":mpv-engine"))
            substitute(module("app.mpvox:player-api")).using(project(":player-api"))
            substitute(module("app.mpvox:player-ui")).using(project(":player-ui"))
            substitute(module("app.mpvox:player-core")).using(project(":player-core"))
        }
    }
}
