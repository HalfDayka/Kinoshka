package hd.kinoshka.desktop

import java.util.Properties

/** Build-time values generated from local.properties / Gradle properties. */
object DesktopBuildInfo {
    private val props: Properties = Properties().apply {
        runCatching {
            // Explicitly use this object's class loader: javaClass inside apply{}
            // would resolve to java.util.Properties (JDK platform loader), which
            // cannot see application resources.
            DesktopBuildInfo::class.java.getResourceAsStream("/kino-build.properties")
                ?.use { load(it) }
        }
    }

    val versionName: String = props.getProperty("versionName", "1.1.10")
    val displayVersion: String = "$versionName (desktop)"
    val isBeta: Boolean = versionName.contains('-')
    val updateServerUrl: String = props.getProperty(
        "updateServerUrl",
        "https://kinoshka.tw1.su/kinoshka/updates.json"
    )
    val updateServerFallbackUrl: String = props.getProperty(
        "updateServerFallbackUrl",
        "https://norden.tw1.su/kinoshka/updates.json"
    )
    val releasesUrl: String = props.getProperty(
        "releasesUrl",
        "https://github.com/HalfDayka/Kinoshka/releases"
    )
    val shikimoriClientId: String = props.getProperty("shikimoriClientId", "")
    val shikimoriClientSecret: String = props.getProperty("shikimoriClientSecret", "")
    val yandexClientId: String = props.getProperty("yandexClientId", "")
    val yandexClientSecret: String = props.getProperty("yandexClientSecret", "")
}
