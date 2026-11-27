plugins {
    id("com.android.application") version "9.4.0" apply false
    id("com.android.kotlin.multiplatform.library") version "9.4.0" apply false
    id("org.jetbrains.kotlin.android") version "2.3.20" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.3.20" apply false
    id("org.jetbrains.kotlin.jvm") version "2.3.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.20" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.20" apply false
    id("com.google.devtools.ksp") version "2.3.9" apply false
    id("org.jetbrains.compose") version "1.12.0" apply false
}

// --- Rust CI tasks ------------------------------------------------------------
// Отдельные точки входа для CI/локальной проверки ядра. Они намеренно падают
// с понятным сообщением, если cargo не установлен (в отличие от сборки
// приложения, где Rust автоматически пропускается и включается Kotlin-фолбэк).
val rustProjectDir = layout.projectDirectory.dir("rust")

fun rustExecutableOnPath(name: String): File? {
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

fun registerCargoTask(
    taskName: String,
    taskDescription: String,
    vararg cargoArgs: String,
) = tasks.register<Exec>(taskName) {
    group = "rust"
    description = taskDescription
    workingDir(rustProjectDir)
    doFirst {
        if (rustExecutableOnPath("cargo") == null) {
            throw GradleException(
                "cargo не найден в PATH. Установите Rust: https://rustup.rs " +
                    "(или используйте сборку приложения с -Pkino.rust.skip=true)."
            )
        }
    }
    commandLine(
        listOf(rustExecutableOnPath("cargo")?.absolutePath ?: "cargo") + cargoArgs.toList()
    )
}

val rustTest = registerCargoTask(
    "rustTest",
    "cargo test --release",
    "test", "--release",
)
val rustClippy = registerCargoTask(
    "rustClippy",
    "cargo clippy --release (без JNI)",
    "clippy", "--release", "--all-targets", "--", "-D", "warnings",
)
val rustClippyJni = registerCargoTask(
    "rustClippyJni",
    "cargo clippy --release с feature jni",
    "clippy", "--release", "--features", "jni", "--all-targets", "--", "-D", "warnings",
)
registerCargoTask("rustBench", "Внутренний бенчмарк ядра", "run", "--release", "--example", "bench")
tasks.register("rustCheck") {
    group = "rust"
    description = "Полная проверка Rust-ядра: тесты + clippy (обычный и JNI)."
    dependsOn(rustTest, rustClippy, rustClippyJni)
}

fun runCommand(vararg command: String): String = runCatching {
    val process = ProcessBuilder(*command)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
    process.waitFor()
    output.ifBlank { "(пусто)" }
}.getOrElse { "не найден" }

tasks.register("rustDoctor") {
    group = "rust"
    description = "Показывает, какие части Rust/Android-тулчейна доступны."
    doLast {
        println("cargo:      ${rustExecutableOnPath("cargo")?.absolutePath ?: "НЕ НАЙДЕН"}")
        println("cargo-ndk:  ${rustExecutableOnPath("cargo-ndk")?.absolutePath ?: "НЕ НАЙДЕН"}")
        println("version:    ${runCommand("cargo", "--version")}")
        println("rustc:      ${runCommand("rustc", "--version")}")
        val targets = runCommand("rustup", "target", "list", "--installed")
        println("targets:\n$targets")
        val props = java.util.Properties()
        rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use {
            props.load(it)
        }
        val sdk = props.getProperty("sdk.dir")
            ?: System.getenv("ANDROID_HOME")
            ?: System.getenv("ANDROID_SDK_ROOT")
        println("ANDROID SDK: ${sdk ?: "НЕ НАЙДЕН"}")
        val ndk = sdk?.let {
            File(it, "ndk").listFiles()?.filter(File::isDirectory)?.maxByOrNull(File::getName)
        }
        println("ANDROID NDK: ${ndk?.absolutePath ?: "НЕ НАЙДЕН"}")
    }
}
