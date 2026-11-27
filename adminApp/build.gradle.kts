import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "hd.kinoshka.admin"
    compileSdk = 37

    defaultConfig {
        applicationId = "hd.kinoshka.admin"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        val localProps = Properties().apply {
            val localFile = rootProject.file("local.properties")
            if (localFile.exists()) {
                localFile.inputStream().use { load(it) }
            }
        }
        val adminTokenRaw = (project.findProperty("KINOSHKA_ADMIN_TOKEN") as String?)
            ?: localProps.getProperty("KINOSHKA_ADMIN_TOKEN")
            ?: System.getenv("KINOSHKA_ADMIN_TOKEN")
            ?: ""
        val adminToken = adminTokenRaw.trim().removeSurrounding("\"").removeSurrounding("'")
        val statsUrlRaw = (project.findProperty("KINOSHKA_ADMIN_STATS_URL") as String?)
            ?: localProps.getProperty("KINOSHKA_ADMIN_STATS_URL")
            ?: "https://kinoshka.tw1.su/kinoshka/api/v1/stats"
        val statsUrl = statsUrlRaw.trim().removeSurrounding("\"").removeSurrounding("'")

        buildConfigField("String", "ADMIN_TOKEN", "\"${adminToken.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
        buildConfigField("String", "ADMIN_STATS_URL", "\"${statsUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val ksProps = Properties().apply {
                val f = rootProject.file("local.properties")
                if (f.exists()) f.inputStream().use { load(it) }
            }
            fun ksProp(name: String) = ksProps.getProperty(name)?.trim().orEmpty()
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
                logger.warn("Admin release signing: no keystore/credentials in local.properties")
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
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.03.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3:1.5.0-alpha22")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
