import org.gradle.language.jvm.tasks.ProcessResources
import java.io.File
import java.util.Properties

plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

dependencies {
    implementation(project(":shared"))    // compose.* accessor'ы депрекейтнуты в CMP ("Specify dependency directly") —
    // версии = связке CMP 1.12.0 (см. whats-new-compose-112).
    implementation("org.jetbrains.compose.runtime:runtime:1.12.0")
    implementation("org.jetbrains.compose.foundation:foundation:1.12.0")
    implementation("org.jetbrains.compose.material3:material3:1.12.0-alpha03")
    implementation("org.jetbrains.compose.ui:ui:1.12.0")
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    testImplementation("junit:junit:4.13.2")
    // Alloha parity test feeds the historical Kotlin parser its JSONObject input.
    testImplementation("org.json:json:20240303")
}

// --- Build info / OAuth secrets -------------------------------------------------
val kinoLocalProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun kinoProp(name: String, default: String): String =
    providers.gradleProperty(name).orNull
        ?: kinoLocalProps.getProperty(name)
        ?: System.getenv(name)
        ?: default

val kinoDesktopVersion = kinoProp("kino.desktop.version", "1.1.11-beta.25")
val kinoBuildInfoDir = layout.buildDirectory.dir("generated/kino-resources")
val generateKinoBuildInfo = tasks.register("generateKinoBuildInfo") {
    val outDir = kinoBuildInfoDir
    val version = kinoDesktopVersion
    val updateUrl = kinoProp("UPDATE_SERVER_URL", "https://kinoshka.tw1.su/kinoshka/updates.json")
    val updateFallback = kinoProp("UPDATE_SERVER_FALLBACK_URL", "https://norden.tw1.su/kinoshka/updates.json")
    val releases = kinoProp("GITHUB_RELEASES_URL", "https://github.com/HalfDayka/Kinoshka/releases")
    val shikiId = kinoProp("SHIKIMORI_CLIENT_ID", "")
    val shikiSecret = kinoProp("SHIKIMORI_CLIENT_SECRET", "")
    val yandexId = kinoProp("YANDEX_DISK_CLIENT_ID", "")
    val yandexSecret = kinoProp("YANDEX_DISK_CLIENT_SECRET", "")
    // Without declared inputs Gradle keeps a stale file when -Pkino.desktop.version
    // changes between builds (e.g. stable -> beta).
    inputs.property("versionName", version)
    inputs.property("updateServerUrl", updateUrl)
    inputs.property("updateServerFallbackUrl", updateFallback)
    inputs.property("releasesUrl", releases)
    inputs.property("shikimoriClientId", shikiId)
    inputs.property("shikimoriClientSecret", shikiSecret)
    inputs.property("yandexClientId", yandexId)
    inputs.property("yandexClientSecret", yandexSecret)
    outputs.dir(outDir)
    doLast {
        val file = outDir.get().file("kino-build.properties").asFile
        file.parentFile.mkdirs()
        file.writeText(
            buildString {
                appendLine("versionName=$version")
                appendLine("updateServerUrl=$updateUrl")
                appendLine("updateServerFallbackUrl=$updateFallback")
                appendLine("releasesUrl=$releases")
                appendLine("shikimoriClientId=$shikiId")
                appendLine("shikimoriClientSecret=$shikiSecret")
                appendLine("yandexClientId=$yandexId")
                appendLine("yandexClientSecret=$yandexSecret")
            },
            Charsets.UTF_8
        )
    }
}
sourceSets["main"].resources.srcDir(kinoBuildInfoDir)
tasks.named<ProcessResources>("processResources") {
    dependsOn(generateKinoBuildInfo)
}

// --- Rust core -----------------------------------------------------------------
// Один и тот же crate собирается для desktop сейчас и для Android позже
// (cargo-ndk + jniLibs). C ABI намеренно крошечный: turbo-разбор и несколько
// строковых функций; Kotlin-реализация остаётся фолбэком.
val rustDir = rootProject.layout.projectDirectory.dir("rust")
val rustTargetDir = layout.buildDirectory.dir("rust-target")
val skipRust = providers.gradleProperty("kino.rust.skip")
    .map { it.toBoolean() }
    .orElse(false)
val requireRust = providers.gradleProperty("kino.rust.require")
    .map { it.toBoolean() }
    .orElse(false)

/** Ищет исполняемый файл в PATH без запуска процесса (важно для configuration time). */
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

val cargoExecutable = executableOnPath("cargo")
val rustSkipReason: String? = when {
    skipRust.get() -> "явно отключено через -Pkino.rust.skip=true"
    cargoExecutable == null -> "cargo не найден в PATH"
    else -> null
}
if (rustSkipReason != null) {
    if (requireRust.get()) {
        throw GradleException(
            "Rust core требуется (-Pkino.rust.require=true), но недоступен: $rustSkipReason. " +
                "Установите Rust (https://rustup.rs) или уберите kino.rust.require."
        )
    }
    logger.warn(
        "[rust] desktop-ядро пропущено: $rustSkipReason. " +
            "Приложение соберётся с Kotlin-фолбэком (turbo/Shiki работают медленнее)."
    )
}

val osName = System.getProperty("os.name").lowercase()
val archName = System.getProperty("os.arch").lowercase()
val nativePlatform = when {
    osName.contains("win") -> "windows"
    osName.contains("mac") -> "macos"
    else -> "linux"
} + "-" + if (archName.contains("aarch64") || archName.contains("arm64")) "arm64" else "x64"

val rustLibName = when {
    nativePlatform.startsWith("windows") -> "kino_core.dll"
    nativePlatform.startsWith("macos") -> "libkino_core.dylib"
    else -> "libkino_core.so"
}
val rustLib = rustTargetDir.map { it.file("release/$rustLibName") }

// --- libmpv в дистрибутиве ------------------------------------------------------
// Rust-ядро и JNA-фолбэк грузят libmpv динамически. В упакованное приложение
// библиотека попадает как app resource (`<app>/app/resources/...`), а не в jar:
// jpackage копирует appResourcesRootDir в resources-папку приложения.
val mpvDir = rootProject.layout.projectDirectory.dir("mpv")
val mpvResourcesDir = layout.buildDirectory.dir("mpv-resources")
val mpvLibraryNames = when {
    nativePlatform.startsWith("windows") -> listOf("libmpv-2.dll", "mpv-2.dll", "libmpv.dll")
    nativePlatform.startsWith("macos") -> listOf("libmpv.2.dylib", "libmpv.dylib")
    else -> listOf("libmpv.so.2", "libmpv.so")
}
val requiredMpvLibrary = mpvLibraryNames.first()
if (!rootProject.file("mpv/$requiredMpvLibrary").isFile) {
    logger.warn(
        "[mpv] mpv/$requiredMpvLibrary не найден: packaged-приложение будет " +
            "искать системный libmpv (tools/fetch-libmpv.ps1 или MPV_PATH)."
    )
}

// Отдельный Sync, а не appResourcesRootDir = mpv/: в inputs попадает только
// сама библиотека, поэтому посторонние файлы в mpv/ не инвалидируют упаковку.
// 120 МБ DLL не дублируется в jar — только в app resources дистрибутива.
// appResourcesRootDir ждёт структуру common/<os>/<target>, поэтому кладём
// библиотеку в common: она нужна всем платформам.
val syncMpvResources = tasks.register<Sync>("syncMpvResources") {
    group = "distribution"
    description = "Копирует libmpv в app resources packaged-приложения."
    from(mpvDir) {
        include(mpvLibraryNames)
    }
    into(mpvResourcesDir.map { it.dir("common") })
}

// prepareAppResources регистрируется compose-плагином при обработке DSL ниже,
// поэтому привязываемся лениво, а не через tasks.named сразу.
tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(syncMpvResources)
}
// AbstractJPackageTask помечает appResourcesDir как @Internal, поэтому без
// явного input'а createDistributable/packageMsi остаются UP-TO-DATE после
// подмены libmpv. Считаем хэш только содержимого staging-папки.
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
    dependsOn(syncMpvResources)
    inputs.dir(mpvResourcesDir)
        .withPropertyName("mpvAppResources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    group = "rust"
    description = "Собирает release-библиотеку нативного ядра (Rust)."
    workingDir(rustDir.asFile)
    // Desktop playback core is opt-in and loads libmpv dynamically at runtime,
    // so the DLL has no hard link-time dependency. Android
    // (app/build.gradle.kts) keeps `--features jni` only.
    commandLine(
        cargoExecutable?.absolutePath ?: "cargo", "build", "--release",
        "--target-dir", rustTargetDir.get().asFile.absolutePath,
        "--features", "mpv"
    )
    inputs.files(
        rustDir.file("Cargo.toml"),
        rustDir.file("Cargo.lock")
    )
    inputs.dir(rustDir.dir("src"))
    outputs.dir(rustTargetDir)
    onlyIf { rustSkipReason == null }
}

// DLL попадает в jar desktopApp: упакованное приложение загружает её из
// classpath (DesktopRustCore), а gradle run — напрямую из build/rust-target.
tasks.named<ProcessResources>("processResources") {
    dependsOn(cargoBuild)
    // Явный -Pkino.rust.skip=true означает «собрать без нативного ядра»,
    // поэтому даже оставшийся от прошлой сборки DLL не кладём в jar.
    if (!skipRust.get()) {
        from(rustLib) {
            into("native/$nativePlatform")
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    if (name == "run") {
        dependsOn(cargoBuild)
        // Rust kino-mpv loads libmpv dynamically; the repo keeps it in mpv/.
        environment("MPV_PATH", rootProject.file("mpv").absolutePath)
        if (skipRust.get()) {
            systemProperty("kino.rust.disable", "true")
        } else {
            systemProperty("kino.core.lib", rustLib.get().asFile.absolutePath)
        }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(cargoBuild)
    environment("MPV_PATH", rootProject.file("mpv").absolutePath)
    // Общие фикстуры для Kotlin и Rust тестов (см. test-fixtures/README.md).
    systemProperty("kino.fixtures", rootProject.file("test-fixtures").absolutePath)
    // Integration tests use a local 127.0.0.1 CDN; production SSRF policy
    // blocks loopback unless this explicit test-only hook is present.
    environment("KINO_STREAM_PROXY_ALLOW_LOOPBACK", "1")
    if (skipRust.get()) {
        systemProperty("kino.rust.disable", "true")
    } else {
        systemProperty("kino.core.lib", rustLib.get().asFile.absolutePath)
    }
}

compose.desktop.application {
    mainClass = "hd.kinoshka.desktop.MainKt"
    // Метаданные нужны и exe (свойства файла), и установщику MSI/DMG/DEB.
    // packageVersion — только числовая часть: prerelease-суффиксы MSI не любит.
    nativeDistributions {
        targetFormats(
            org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi,
            org.jetbrains.compose.desktop.application.dsl.TargetFormat.Deb,
            org.jetbrains.compose.desktop.application.dsl.TargetFormat.Dmg,
        )
        // Gson (Retrofit) инстанцирует data-классы без no-arg конструктора
        // через sun.misc.Unsafe из jdk.unsupported. Без модуля упакованное
        // приложение падает на разборе ответов Kinopoisk API
        // ("Cannot allocate class ... FilmDetails").
        modules("jdk.unsupported", "jdk.httpserver")
        packageName = "Kinoshka"
        packageVersion = "1.1.35"
        // libmpv-2.dll (~115 МБ) уезжает в <app>/app/resources и грузится
        // kino_core/JNA по пути рядом с exe; в jar её нет.
        appResourcesRootDir.set(mpvResourcesDir)
        // MSI (WiX/light.exe) пишет эти строки в базу с code page 1252:
        // кириллица и «—» дают LGHT0311 и exit code 311. Русский UI приложения
        // это не затрагивает, ASCII нужен только метаданным установщика/exe.
        description = "Kinoshka - movies, TV series and anime on PC"
        copyright = "(c) 2026 Kinoshka"
        vendor = "Kinoshka"
        windows {
            iconFile.set(project.file("src/main/resources/icons/kinoshka.ico"))
            menuGroup = "Kinoshka"
            // Стабильный UUID: апгрейд ставится поверх прежней версии, а не рядом.
            upgradeUuid = "cf18f06c-b95a-4639-b1df-8a2681bacf6c"
            dirChooser = true
            perUserInstall = true
            shortcut = true
        }
        macOS {
            iconFile.set(project.file("src/main/resources/icons/kinoshka.icns"))
        }
        linux {
            iconFile.set(project.file("src/main/resources/icons/kinoshka.png"))
            packageName = "kinoshka"
        }
    }
}
