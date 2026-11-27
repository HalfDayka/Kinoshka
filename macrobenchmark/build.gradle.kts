plugins {
    id("com.android.test")
}

android {
    namespace = "hd.kinoshka.macrobenchmark"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The benchmark APK instruments the real app; it must be built next to it.
    targetProjectPath = ":app"
}

dependencies {
    // Macrobenchmark runtime (rule, StartupTimingMetric, FrameTimingMetric, UiDevice).
    implementation("androidx.benchmark:benchmark-macro-junit4:1.5.0")

    // JUnit4 runner used by @RunWith(AndroidJUnit4::class).
    implementation("androidx.test.ext:junit:1.3.0")
    implementation("androidx.test:runner:1.7.0")
    implementation("androidx.test:core:1.7.0")

    // UiAutomator is the transport for the feed swipe benchmark.
    implementation("androidx.test.uiautomator:uiautomator:2.4.1")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
