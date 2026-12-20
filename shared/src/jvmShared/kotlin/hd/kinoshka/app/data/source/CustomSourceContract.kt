package hd.kinoshka.app.data.source

/**
 * Версия контракта пользовательских источников (EMBED/STREMIO).
 *
 * Старые записи реестра без явного поля версии считаются v1. Для JS-плагинов
 * контракт версионируется отдельно через `manifest().kinoshkaApi`
 * ([JsSandbox.JS_API_VERSION]).
 */
const val CUSTOM_SOURCE_CONTRACT_VERSION = 1

/** Итог проверки совместимости пользовательского источника с приложением. */
data class CustomSourceCompatibility(
    val supported: Boolean,
    val version: Int,
    val message: String? = null
)

/**
 * Версия контракта записи источника. Для PLUGIN это версия API песочницы
 * ([JsSandbox.JS_API_VERSION]), для EMBED/STREMIO — [CUSTOM_SOURCE_CONTRACT_VERSION].
 */
fun CustomSource.contractVersion(): Int = when (kind) {
    CustomSourceKind.PLUGIN -> JsSandbox.JS_API_VERSION
    CustomSourceKind.EMBED, CustomSourceKind.STREMIO -> CUSTOM_SOURCE_CONTRACT_VERSION
}

/** Проверка совместимости вида источника и версии его контракта (kinoshkaApi у плагинов). */
fun customSourceCompatibility(
    kind: CustomSourceKind,
    version: Int = if (kind == CustomSourceKind.PLUGIN) {
        JsSandbox.JS_API_VERSION
    } else {
        CUSTOM_SOURCE_CONTRACT_VERSION
    }
): CustomSourceCompatibility = when (kind) {
    CustomSourceKind.EMBED, CustomSourceKind.STREMIO -> if (version == CUSTOM_SOURCE_CONTRACT_VERSION) {
        CustomSourceCompatibility(supported = true, version = version, message = null)
    } else {
        CustomSourceCompatibility(
            supported = false,
            version = version,
            message = "Версия контракта источника $version не поддерживается " +
                "(приложение поддерживает $CUSTOM_SOURCE_CONTRACT_VERSION)"
        )
    }
    CustomSourceKind.PLUGIN -> if (version == JsSandbox.JS_API_VERSION) {
        CustomSourceCompatibility(supported = true, version = version, message = null)
    } else {
        CustomSourceCompatibility(
            supported = false,
            version = version,
            message = "Плагин заявляет kinoshkaApi=$version, " +
                "приложение поддерживает только ${JsSandbox.JS_API_VERSION}"
        )
    }
}

/** Совместимость записи источника; [manifestApi] — `kinoshkaApi` из manifest() плагина. */
fun CustomSource.compatibility(manifestApi: Int? = null): CustomSourceCompatibility =
    customSourceCompatibility(
        kind = kind,
        version = if (kind == CustomSourceKind.PLUGIN && manifestApi != null) manifestApi else contractVersion()
    )

/** Совместимость манифеста плагина с текущим контрактом песочницы. */
fun JsSandbox.JsManifest.compatibility(): CustomSourceCompatibility =
    customSourceCompatibility(CustomSourceKind.PLUGIN, api)
