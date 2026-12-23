import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// Release остаётся ARM-only. Для локального Android TV/эмулятора можно собрать
// debug с одной x86 ABI: `-Pkino.debugAbi=x86` (или x86_64). mpv-AAR содержит
// обе x86-библиотеки, Rust core собирается cargo-ndk тем же списком.
val debugAbi = providers.gradleProperty("kino.debugAbi").orNull?.trim()?.takeIf { it.isNotEmpty() }
val rustTargetAbis = when (debugAbi) {
    null -> listOf("arm64-v8a", "armeabi-v7a")
    "x86", "x86_64", "arm64-v8a", "armeabi-v7a" -> listOf(debugAbi)
    else -> error("Неизвестный -Pkino.debugAbi=$debugAbi (x86, x86_64, arm64-v8a, armeabi-v7a)")
}

android {
    namespace = "hd.kinoshka.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "hd.kinoshka.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 114
        versionName = "1.2.1-beta.41"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        // mpv-AAR тащит нативные библиотеки для 4 ABI; x86/x86_64 нужны только
        // локальному эмулятору/TV-стенду (`-Pkino.debugAbi=x86`).
        ndk {
            abiFilters += rustTargetAbis
        }

        val localProps = Properties().apply {
            val localFile = rootProject.file("local.properties")
            if (localFile.exists()) {
                localFile.inputStream().use { load(it) }
            }
        }
        val apiKeyRaw = (project.findProperty("KP_API_KEY") as String?)
            ?: localProps.getProperty("KP_API_KEY")
            ?: System.getenv("KP_API_KEY")
            ?: ""
        val apiKey = apiKeyRaw.trim().removeSurrounding("\"").removeSurrounding("'")
        val githubReleasesUrlRaw = (project.findProperty("GITHUB_RELEASES_URL") as String?)
            ?: localProps.getProperty("GITHUB_RELEASES_URL")
            ?: System.getenv("GITHUB_RELEASES_URL")
            ?: ""
        val githubReleasesUrl = githubReleasesUrlRaw.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
        val updateServerUrlRaw = (project.findProperty("UPDATE_SERVER_URL") as String?)
            ?: localProps.getProperty("UPDATE_SERVER_URL")
            ?: System.getenv("UPDATE_SERVER_URL")
            ?: "https://kinoshka.tw1.su/kinoshka/updates.json"
        val updateServerUrl = updateServerUrlRaw.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
        val updateServerFallbackUrlRaw = (project.findProperty("UPDATE_SERVER_FALLBACK_URL") as String?)
            ?: localProps.getProperty("UPDATE_SERVER_FALLBACK_URL")
            ?: System.getenv("UPDATE_SERVER_FALLBACK_URL")
            ?: "https://norden.tw1.su/kinoshka/updates.json"
        val updateServerFallbackUrl = updateServerFallbackUrlRaw.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
        buildConfigField("String", "KP_API_KEY", "\"$apiKey\"")
        buildConfigField("String", "GITHUB_RELEASES_URL", "\"$githubReleasesUrl\"")
        buildConfigField("String", "UPDATE_SERVER_URL", "\"$updateServerUrl\"")
        buildConfigField("String", "UPDATE_SERVER_FALLBACK_URL", "\"$updateServerFallbackUrl\"")
        buildConfigField("boolean", "ENABLE_UPDATE_FEATURE", "true")
        buildConfigField("boolean", "SCOPED_STORAGE_ONLY", "false")
        buildConfigField("String", "GIT_SHA", "\"unknown\"")

        val shikimoriClientId = (localProps.getProperty("SHIKIMORI_CLIENT_ID") ?: "").trim().removeSurrounding("\"").removeSurrounding("'")
        val shikimoriClientSecret = (localProps.getProperty("SHIKIMORI_CLIENT_SECRET") ?: "").trim().removeSurrounding("\"").removeSurrounding("'")
        buildConfigField("String", "SHIKIMORI_CLIENT_ID", "\"$shikimoriClientId\"")
        buildConfigField("String", "SHIKIMORI_CLIENT_SECRET", "\"$shikimoriClientSecret\"")

        val yandexDiskClientId = (localProps.getProperty("YANDEX_DISK_CLIENT_ID") ?: "").trim().removeSurrounding("\"").removeSurrounding("'")
        val yandexDiskClientSecret = (localProps.getProperty("YANDEX_DISK_CLIENT_SECRET") ?: "").trim().removeSurrounding("\"").removeSurrounding("'")
        buildConfigField("String", "YANDEX_DISK_CLIENT_ID", "\"$yandexDiskClientId\"")
        buildConfigField("String", "YANDEX_DISK_CLIENT_SECRET", "\"$yandexDiskClientSecret\"")

        // YouTube Data API для InnerTube-резолва трейлеров (в коде ключей нет).
        val youtubeApiKey = ((project.findProperty("YOUTUBE_API_KEY") as String?)
            ?: localProps.getProperty("YOUTUBE_API_KEY")
            ?: System.getenv("YOUTUBE_API_KEY")
            ?: "").trim().removeSurrounding("\"").removeSurrounding("'")
        buildConfigField("String", "YOUTUBE_API_KEY", "\"$youtubeApiKey\"")

        // Подписанная удалённая конфигурация источников (без исполняемого кода).
        // URL: local.properties / -PREMOTE_CONFIG_URL / env REMOTE_CONFIG_URL.
        val remoteConfigUrlRaw = (project.findProperty("REMOTE_CONFIG_URL") as String?)
            ?: localProps.getProperty("REMOTE_CONFIG_URL")
            ?: System.getenv("REMOTE_CONFIG_URL")
            ?: "https://kinoshka.tw1.su/kinoshka/remote-config.json"
        val remoteConfigUrl = remoteConfigUrlRaw.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
        // Публичный ключ EC P-256: base64 DER SubjectPublicKeyInfo одной строкой или PEM
        // (переводы строк допустимы; литеральные "\n" также разворачиваются). Пусто =
        // доставка выключена (сеть не используется).
        val remoteConfigPublicKeyRaw = (project.findProperty("REMOTE_CONFIG_PUBLIC_KEY") as String?)
            ?: localProps.getProperty("REMOTE_CONFIG_PUBLIC_KEY")
            ?: System.getenv("REMOTE_CONFIG_PUBLIC_KEY")
            ?: ""
        val remoteConfigPublicKey = remoteConfigPublicKeyRaw.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .replace("\r\n", "\n")
            .replace("\\n", "\n")
            .trim()
        fun buildConfigString(value: String): String = buildString {
            append('"')
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }
        buildConfigField("String", "REMOTE_CONFIG_URL", buildConfigString(remoteConfigUrl))
        buildConfigField("String", "REMOTE_CONFIG_PUBLIC_KEY", buildConfigString(remoteConfigPublicKey))
    }

    buildTypes {
        debug {
            // Coexists with the signed release build; the debug bridge lives only here.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Release-подпись тем же ключом, что в Studio (Generate Signed Bundle/APK).
            // Креды — в gitignored local.properties (RELEASE_STORE_*); без них в логе
            // warning и сборка молча остаётся unsigned (на телефон не встанет).
            val ksProps = Properties().apply {
                val f = rootProject.file("local.properties")
                if (f.exists()) f.inputStream().use { load(it) }
            }
            fun ksProp(name: String) = ksProps.getProperty(name)?.trim().orEmpty()
            // Путь в properties — прямыми слешами (D:/Works/Keys/...) либо \\:
            // одиночный backslash java.util.Properties съедает как escape.
            val ksFile = rootProject.file(
                ksProp("RELEASE_STORE_FILE").ifEmpty { "D:\\Works\\Keys\\kinoshka-release.jks" }
            )
            val ksStorePass = ksProp("RELEASE_STORE_PASSWORD")
            val ksAlias = ksProp("RELEASE_KEY_ALIAS").ifEmpty { "kinoshka" }
            val ksKeyPass = ksProp("RELEASE_KEY_PASSWORD")
            if (ksFile.exists() && ksStorePass.isNotEmpty() && ksKeyPass.isNotEmpty()) {
                signingConfig = signingConfigs.create("releaseKey") {
                    storeFile = ksFile
                    storePassword = ksStorePass
                    keyAlias = ksAlias
                    keyPassword = ksKeyPass
                }
            } else {
                logger.warn("Release signing: no keystore/credentials (RELEASE_STORE_* in local.properties) — APK/AAB will be UNSIGNED")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        viewBinding = true
    }

    testOptions {
        // android.util.Log в JVM-тестах: возвращать дефолты вместо "not mocked"
        // (KLog дёргается из тестируемого кода — пагинатор, резолверы).
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // mediainfo используется только браузерным UI mpvEx, который недостижим
            // из Kinoshka; нативные библиотеки (8.7 МБ на ABI) в APK не нужны.
            excludes += listOf(
                "lib/**/libmediainfo.so",
                "lib/**/libzen.so"
            )
        }
    }
}

// --- Rust core (Android) ------------------------------------------------------
// Тот же crate, что desktop, но собранный cargo-ndk под ABI из defaultConfig.
// .so кладутся в generated/jniLibs; без cargo-ndk/NDK сборка отключается
// через -Pkino.rust.skip=true, и приложение работает на Kotlin-фолбэке.
val rustDir = rootProject.layout.projectDirectory.dir("rust")
val rustJniLibsDir = layout.buildDirectory.dir("generated/rustJniLibs")
val skipRust = providers.gradleProperty("kino.rust.skip")
    .map { it.toBoolean() }
    .orElse(false)
val requireRust = providers.gradleProperty("kino.rust.require")
    .map { it.toBoolean() }
    .orElse(false)

/** Ищет исполняемый файл в PATH без запуска процесса (configuration time). */
fun executableOnPath(name: String): File? {
    val path = System.getenv("PATH").orEmpty()
    if (path.isBlank()) return null
    val extensions = if (System.getProperty("os.name").lowercase().contains("win")) {
        listOf(".exe", ".cmd", ".bat", "")
    } else {
        listOf("")
    }
    return path.split(File.pathSeparatorChar)
        .asSequence()
        .filter { it.isNotBlank() }
        .flatMap { dir -> extensions.asSequence().map { File(dir, name + it) } }
        .firstOrNull { it.isFile && it.canExecute() }
}

val androidSdkDir: File? = run {
    val props = Properties()
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use {
        props.load(it)
    }
    props.getProperty("sdk.dir")?.let(::File)
        ?: System.getenv("ANDROID_HOME")?.let(::File)
        ?: System.getenv("ANDROID_SDK_ROOT")?.let(::File)
}
val androidNdkDir: File? = androidSdkDir
    ?.resolve("ndk")
    ?.listFiles()
    ?.filter { it.isDirectory }
    ?.maxByOrNull { it.name }
val cargoExecutable = executableOnPath("cargo")
val cargoNdkExecutable = executableOnPath("cargo-ndk")
val rustSkipReason: String? = when {
    skipRust.get() -> "явно отключено через -Pkino.rust.skip=true"
    cargoExecutable == null -> "cargo не найден в PATH"
    cargoNdkExecutable == null -> "cargo-ndk не найден в PATH (cargo install cargo-ndk)"
    androidSdkDir == null -> "Android SDK не найден (local.properties sdk.dir / ANDROID_HOME)"
    androidNdkDir == null -> "Android NDK не найден в ${androidSdkDir}/ndk"
    else -> null
}
if (rustSkipReason != null) {
    if (requireRust.get()) {
        throw GradleException(
            "Rust core для Android требуется (-Pkino.rust.require=true), но недоступен: " +
                "$rustSkipReason. Установите инструменты или уберите kino.rust.require."
        )
    }
    logger.warn(
        "[rust] Android-ядро пропущено: $rustSkipReason. " +
            "APK соберётся с Kotlin-фолбэком (turbo/Shiki работают медленнее)."
    )
}

val cargoNdkBuild = tasks.register<Exec>("cargoNdkBuild") {
    group = "rust"
    description = "Собирает libkino_core.so для Android (${rustTargetAbis.joinToString()})."
    workingDir(rustDir.asFile)
    androidNdkDir?.let { environment("ANDROID_NDK_HOME", it.absolutePath) }
    commandLine(
        listOf(cargoExecutable?.absolutePath ?: "cargo", "ndk") +
            rustTargetAbis.flatMap { listOf("-t", it) } +
            listOf(
                "-o", rustJniLibsDir.get().asFile.absolutePath,
                "build", "--release", "--features", "jni,mpv"
            )
    )
    inputs.files(
        rustDir.file("Cargo.toml"),
        rustDir.file("Cargo.lock")
    )
    inputs.dir(rustDir.dir("src"))
    outputs.dir(rustJniLibsDir)
    onlyIf { rustSkipReason == null }
}

android.sourceSets.getByName("main").jniLibs.srcDir(rustJniLibsDir.get().asFile.absolutePath)

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(cargoNdkBuild) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.03.00")

    implementation(project(":shared"))
    // Shared libmpv/JNI engine and player UI contracts from MPVox (mavenLocal).
    implementation("app.mpvox:mpv-engine:0.1.1")
    implementation("app.mpvox:player-api:0.1.6")
    implementation("app.mpvox:player-ui:0.1.23")
    implementation("app.mpvox:player-core:0.6.6")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3:1.5.0-alpha22")
    implementation("androidx.compose.material:material")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.compose.animation:animation-graphics")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("com.google.android.material:material:1.14.0")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.retrofit2:retrofit:3.0.0")
    implementation("com.squareup.retrofit2:converter-gson:3.0.0")
    implementation("com.squareup.okhttp3:logging-interceptor:5.4.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    val media3Version = "1.10.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")

    // Chromecast: отправка текущего потока на ТВ (тянет mediarouter для диалога выбора).
    implementation("com.google.android.gms:play-services-cast-framework:23.0.0")

    implementation("androidx.media:media:1.8.0")
    implementation(files("libs/mpv-android-lib-v0.0.1.aar"))

    // Koin
    implementation("io.insert-koin:koin-core:4.2.2")
    implementation("io.insert-koin:koin-android:4.2.2")
    implementation("io.insert-koin:koin-compose:4.2.2")
    implementation("io.insert-koin:koin-compose-viewmodel:4.2.2")

    // Room
    val roomVersion = "2.8.4"
    implementation("androidx.room:room-runtime:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")

    // Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    // Seeker, preference, reorderable, scrollbar
    implementation("com.github.abdallahmehiz:seeker:2.0.1")
    implementation("me.zhanghai.compose.preference:preference:2.2.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    implementation("com.github.nanihadesuka:LazyColumnScrollbar:2.2.0")

    // Network protocols
    implementation("commons-net:commons-net:3.13.0")
    implementation("com.hierynomus:smbj:0.14.0")
    // Android provides XmlPullParser; xpp3 bundled by Sardine conflicts with it during R8.
    implementation("com.github.thegrizzlylabs:sardine-android:0.8") {
        exclude(group = "xpp3", module = "xpp3")
    }
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Other utilities
    implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.5.0")
    implementation("io.github.yubyf:truetypeparser-light:2.1.4")
    implementation("com.github.K1rakishou:Fuck-Storage-Access-Framework:1.1.3")
    implementation("com.google.accompanist:accompanist-permissions:0.37.3")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.constraintlayout:constraintlayout-compose:1.1.1")
    // ProxyController для входа в Rutracker через пользовательский прокси (WebView ignores OkHttp).
    implementation("androidx.webkit:webkit:1.10.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.github.marlboro-advance:mediainfoAndroid:v1.0.0-fix")

    // Security - encrypted preferences for tokens
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Unit tests
    testImplementation("junit:junit:4.13.2")

    // Instrumented: CastRelayServer гоняем на устройстве с фейковым апстримом.
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    // Real org.json instead of the mockable Android stub: resolvers parse JSON responses
    // (ddbb/kinobox player lists) and their tests assert on the parsed output.
    testImplementation("org.json:json:20240303")

    // Navigation3 for mpvEx
    implementation("androidx.navigation3:navigation3-runtime:1.1.3")
    implementation("androidx.navigation3:navigation3-ui:1.1.3")
}

// Общие фикстуры для Kotlin и Rust тестов (см. test-fixtures/README.md).
tasks.withType<Test>().configureEach {
    systemProperty("kino.fixtures", rootProject.file("test-fixtures").absolutePath)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=kotlin.RequiresOptIn",
            "-opt-in=com.google.accompanist.permissions.ExperimentalPermissionsApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "-opt-in=androidx.compose.material.ExperimentalMaterialApi"
        )
    }
}



















