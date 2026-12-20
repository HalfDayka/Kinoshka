package hd.kinoshka.desktop

import java.io.File

/**
 * Загрузчик общих тестовых фикстур из каталога `test-fixtures/`
 * (см. `test-fixtures/README.md`) для desktop-тестов.
 *
 * Путь к каталогу Gradle передаёт через system property `kino.fixtures`.
 * Если свойство не задано (например, тест запущен из IDE), каталог ищется
 * вверх от `user.dir`.
 */
object SourceFixtureLoader {

    private const val FIXTURES_PROPERTY = "kino.fixtures"
    private const val FIXTURES_DIR_NAME = "test-fixtures"

    /** Корневой каталог `test-fixtures`. */
    val root: File by lazy { resolveRoot() }

    /** Путь к файлу/каталогу внутри `test-fixtures` (путь должен быть относительным). */
    fun path(relativePath: String): File = File(root, normalize(relativePath))

    /** Есть ли файл фикстуры по указанному относительному пути. */
    fun exists(relativePath: String): Boolean = path(relativePath).isFile

    /** Читает текстовую фикстуру в UTF-8. */
    fun text(relativePath: String): String {
        val file = path(relativePath)
        if (!file.isFile) {
            throw IllegalArgumentException(
                "Фикстура '$relativePath' не найдена (ожидался файл ${file.absolutePath}). " +
                    "Каталог test-fixtures: ${root.absolutePath}. " +
                    "Проверьте, что тест запущен через Gradle с -D$FIXTURES_PROPERTY " +
                    "или что каталог $FIXTURES_DIR_NAME лежит выше user.dir."
            )
        }
        return file.readText(Charsets.UTF_8)
    }

    /**
     * Все файлы внутри `relativeDir` (рекурсивно), отсортированные.
     * Возвращает пути относительно корня `test-fixtures`, пригодные для [text].
     * Для несуществующего каталога возвращает пустой список.
     */
    fun list(relativeDir: String): List<String> {
        val dir = path(relativeDir)
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .sorted()
            .toList()
    }

    private fun normalize(relativePath: String): String {
        val normalized = relativePath.trim().replace('\\', '/')
        require(normalized.isNotEmpty()) { "Пустой путь к фикстуре" }
        require(!normalized.startsWith("/") && !Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
            "Путь к фикстуре должен быть относительным: '$relativePath'"
        }
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.isNotEmpty() && parts.none { it == ".." }) {
            "Путь к фикстуре не должен выходить за пределы test-fixtures: '$relativePath'"
        }
        return parts.joinToString("/")
    }

    private fun resolveRoot(): File {
        val configured = System.getProperty(FIXTURES_PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }
        if (configured != null) {
            val configuredDir = File(configured).absoluteFile
            if (configuredDir.isDirectory) return configuredDir
        }

        val userDir = System.getProperty("user.dir")?.takeIf { it.isNotBlank() } ?: "."
        var candidate: File? = File(userDir).absoluteFile
        while (candidate != null) {
            val fixtures = File(candidate, FIXTURES_DIR_NAME)
            if (fixtures.isDirectory) return fixtures
            candidate = candidate.parentFile
        }

        val propertyHint = if (configured != null) {
            "Свойство $FIXTURES_PROPERTY указывает на несуществующий каталог: $configured."
        } else {
            "Свойство $FIXTURES_PROPERTY не задано."
        }
        throw IllegalStateException(
            "Не найден каталог $FIXTURES_DIR_NAME. $propertyHint " +
                "Поиск вверх от user.dir=$userDir не дал результата."
        )
    }
}
