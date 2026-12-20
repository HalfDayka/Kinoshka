package hd.kinoshka.app.data.source

/**
 * Чистый (без сети) вывод статуса и человекочитаемого сообщения из результатов этапов.
 *
 * Правила [evaluate]:
 * 1. `AUTH_REQUIRED` на любом этапе → [SourceHealthStatus.AUTH_REQUIRED].
 * 2. Явный `REGION_RESTRICTED` на любом этапе → [SourceHealthStatus.REGION_RESTRICTED].
 * 3. Структурная несовместимость на критичном этапе → [SourceHealthStatus.INCOMPATIBLE]:
 *    - `RESPONSE_FORMAT_CHANGED` и `INVALID_MANIFEST` — на любом этапе каталога/потока;
 *    - `PARSE_FAILED` и `UNSUPPORTED_FORMAT` — только на этапах каталога
 *      (ENDPOINT…EPISODES); на этапах потока (STREAM_RESOLVE/MANIFEST/MEDIA_DATA)
 *      это деградация, потому что каталог уже работает.
 * 4. Провал `ENDPOINT` (сетевая ошибка, HTTP 5xx/429/403 и т.п.) → [SourceHealthStatus.UNAVAILABLE].
 * 5. Провал `SEARCH` (не «не найдено») → [SourceHealthStatus.UNAVAILABLE].
 * 6. Провал более позднего этапа при уже пройденных ранних → [SourceHealthStatus.DEGRADED].
 * 7. Провал раннего этапа без пройденных до него → [SourceHealthStatus.UNAVAILABLE].
 * 8. Только `INCONCLUSIVE`/пустые/`SKIPPED` данные (в том числе `TITLE_NOT_FOUND`,
 *    `TRANSLATION_NOT_FOUND`, `EPISODE_NOT_FOUND`) → [SourceHealthStatus.UNKNOWN]:
 *    проверочный тайтл исчез или ответил валидной пустотой — это не красный статус.
 * 9. Все применимые этапы `PASSED` (`SKIPPED` допустимы) → [SourceHealthStatus.HEALTHY].
 *
 * HTTP 200 с пустым или изменившимся ответом не может дать HEALTHY: проба обязана
 * отметить такой этап как INCONCLUSIVE (→ UNKNOWN) или FAILED (→ INCOMPATIBLE/DEGRADED).
 */
object SourceHealthEvaluator {
    private val NETWORK_CODES = setOf(
        SourceErrorCode.NETWORK_UNAVAILABLE,
        SourceErrorCode.DNS_FAILURE,
        SourceErrorCode.CONNECTION_TIMEOUT,
        SourceErrorCode.READ_TIMEOUT
    )

    private val CATALOG_STAGES = setOf(
        SourceStage.ENDPOINT,
        SourceStage.SEARCH,
        SourceStage.TITLE_MATCH,
        SourceStage.TRANSLATIONS,
        SourceStage.EPISODES
    )

    private val STREAM_STAGES = setOf(
        SourceStage.STREAM_RESOLVE,
        SourceStage.MANIFEST,
        SourceStage.MEDIA_DATA,
        SourceStage.PLAYER_OPEN,
        SourceStage.FIRST_FRAME
    )

    /** Коды, означающие «проверочный тайтл/серия не найдены», а не поломку источника. */
    private val INCONCLUSIVE_CODES = setOf(
        SourceErrorCode.TITLE_NOT_FOUND,
        SourceErrorCode.TRANSLATION_NOT_FOUND,
        SourceErrorCode.EPISODE_NOT_FOUND
    )

    private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val TOKEN_REGEX = Regex("""(?i)(?<![a-zа-яё])token\S*""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    /** Убирает из сообщения сырые URL и фрагменты с token, чтобы не светить их в UI/логах. */
    fun sanitizeMessage(raw: String): String {
        val withoutUrls = URL_REGEX.replace(raw, "")
        val withoutTokens = TOKEN_REGEX.replace(withoutUrls, "")
        return WHITESPACE_REGEX.replace(withoutTokens, " ").trim().ifEmpty { "Нет данных" }
    }

    /** Выводит итоговый статус из этапов; пустой список → UNKNOWN. */
    fun evaluate(stages: List<SourceStageResult>): SourceHealthStatus {
        if (stages.isEmpty()) return SourceHealthStatus.UNKNOWN

        val failed = stages.filter { it.status == SourceStageStatus.FAILED }
        val failures = failed.mapNotNull { it.failure }

        if (failures.any { it.code == SourceErrorCode.AUTH_REQUIRED }) {
            return SourceHealthStatus.AUTH_REQUIRED
        }
        if (failures.any { it.code == SourceErrorCode.REGION_RESTRICTED }) {
            return SourceHealthStatus.REGION_RESTRICTED
        }
        if (failed.any { isStructuralIncompatibility(it) }) {
            return SourceHealthStatus.INCOMPATIBLE
        }

        val realFailures = failed.filter { it.failure?.code !in INCONCLUSIVE_CODES }
        if (realFailures.isNotEmpty()) {
            if (realFailures.any { it.stage == SourceStage.ENDPOINT }) {
                return SourceHealthStatus.UNAVAILABLE
            }
            if (realFailures.any { it.stage == SourceStage.SEARCH }) {
                return SourceHealthStatus.UNAVAILABLE
            }
            val firstFailureOrdinal = realFailures.minOf { it.stage.ordinal }
            val hasEarlierPassed = stages.any {
                it.status == SourceStageStatus.PASSED && it.stage.ordinal < firstFailureOrdinal
            }
            return if (hasEarlierPassed) SourceHealthStatus.DEGRADED else SourceHealthStatus.UNAVAILABLE
        }

        // Остались только «не найдено» (FAILED с inconclusive-кодом) и/или INCONCLUSIVE.
        if (failed.isNotEmpty() || stages.any { it.status == SourceStageStatus.INCONCLUSIVE }) {
            return SourceHealthStatus.UNKNOWN
        }
        if (stages.any { it.status == SourceStageStatus.PASSED }) {
            return SourceHealthStatus.HEALTHY
        }
        return SourceHealthStatus.UNKNOWN
    }

    /**
     * Короткое русское сообщение по статусу и этапам. Никогда не содержит URL/токенов
     * и названий проверочных тайтлов (важно для 18+).
     */
    fun messageFor(status: SourceHealthStatus, stages: List<SourceStageResult>): String {
        val raw = when (status) {
            SourceHealthStatus.HEALTHY -> {
                val deepStream = stages.any {
                    it.stage in STREAM_STAGES && it.status == SourceStageStatus.PASSED
                }
                val hasCatalog = stages.any {
                    (it.stage == SourceStage.TRANSLATIONS || it.stage == SourceStage.EPISODES) &&
                        it.status == SourceStageStatus.PASSED
                }
                val hasSearch = stages.any {
                    it.stage == SourceStage.SEARCH && it.status == SourceStageStatus.PASSED
                }
                when {
                    deepStream -> "OK: каталог и поток"
                    hasCatalog -> "OK: каталог и озвучки"
                    hasSearch -> "OK: поиск отвечает"
                    else -> "OK: источник отвечает"
                }
            }
            SourceHealthStatus.DEGRADED -> {
                val failure = pickPrimaryFailure(stages)
                val stage = failure?.stage
                val code = failure?.code ?: SourceErrorCode.UNKNOWN
                val searchOk = stages.any {
                    it.stage == SourceStage.SEARCH && it.status == SourceStageStatus.PASSED
                }
                val tail = "${stageLabel(stage)} — ${codeLabel(code)}"
                if (searchOk) "Частично: поиск OK, $tail" else "Частично: $tail"
            }
            SourceHealthStatus.UNAVAILABLE -> {
                val failure = pickPrimaryFailure(stages)
                val stage = failure?.stage
                val code = failure?.code ?: SourceErrorCode.UNKNOWN
                when {
                    code == SourceErrorCode.CONNECTION_TIMEOUT ||
                        code == SourceErrorCode.READ_TIMEOUT -> "Недоступен: таймаут сети"
                    code == SourceErrorCode.NETWORK_UNAVAILABLE -> "Недоступен: сеть недоступна"
                    code == SourceErrorCode.DNS_FAILURE -> "Недоступен: DNS не отвечает"
                    code == SourceErrorCode.HTTP_SERVER_ERROR -> "Недоступен: ошибка сервера"
                    code == SourceErrorCode.HTTP_RATE_LIMIT -> "Недоступен: лимит запросов"
                    code == SourceErrorCode.ACCESS_DENIED -> "Недоступен: доступ запрещён"
                    stage == SourceStage.ENDPOINT -> "Недоступен: хост не отвечает"
                    stage == SourceStage.SEARCH -> "Недоступен: поиск — ${codeLabel(code)}"
                    else -> "Недоступен: ${stageLabel(stage)} — ${codeLabel(code)}"
                }
            }
            SourceHealthStatus.REGION_RESTRICTED ->
                "Регион ограничен: нужен VPN или прокси"
            SourceHealthStatus.AUTH_REQUIRED -> "Требуется авторизация"
            SourceHealthStatus.INCOMPATIBLE -> {
                val failure = pickStructuralFailure(stages) ?: pickPrimaryFailure(stages)
                if (failure?.code == SourceErrorCode.INVALID_MANIFEST) {
                    "Требуется обновление: изменился формат манифеста"
                } else {
                    "Требуется обновление: изменился формат ответа"
                }
            }
            SourceHealthStatus.UNKNOWN -> {
                val codes = stages.mapNotNull { it.failure?.code }
                when {
                    codes.any { it == SourceErrorCode.TITLE_NOT_FOUND } ||
                        stages.any {
                            it.stage == SourceStage.TITLE_MATCH &&
                                it.status == SourceStageStatus.INCONCLUSIVE
                        } -> "Не проверено: проверочный тайтл не найден"
                    codes.any {
                        it == SourceErrorCode.TRANSLATION_NOT_FOUND ||
                            it == SourceErrorCode.EPISODE_NOT_FOUND
                    } -> "Не проверено: проверочные данные не найдены"
                    stages.any { it.status == SourceStageStatus.INCONCLUSIVE } ->
                        "Не проверено: недостаточно данных"
                    else -> "Не проверено: нет данных"
                }
            }
            SourceHealthStatus.DISABLED -> "Источник отключён"
        }
        return sanitizeMessage(raw)
    }

    /**
     * Собирает [SourceHealth] из этапов: статус и сообщение вычисляются здесь,
     * `ok` = true только для HEALTHY/DEGRADED, `lastSuccessAtMs` обновляется при ok.
     */
    fun fromStages(
        id: String,
        stages: List<SourceStageResult>,
        latencyMs: Long,
        deep: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        lastSuccessAtMs: Long? = null,
        messageOverride: String? = null
    ): SourceHealth {
        val status = evaluate(stages)
        val ok = status.isOk
        val message = sanitizeMessage(
            messageOverride?.takeIf { it.isNotBlank() } ?: messageFor(status, stages)
        )
        return SourceHealth(
            id = id,
            ok = ok,
            latencyMs = latencyMs.coerceAtLeast(0L),
            message = message,
            status = status,
            stages = stages,
            lastCheckedAtMs = nowMs,
            lastSuccessAtMs = if (ok) nowMs else lastSuccessAtMs,
            deep = deep
        )
    }

    /**
     * Legacy-проба: ok → HEALTHY, fail → UNAVAILABLE, в stages один ENDPOINT.
     * Сообщение сохраняется (кроме очистки URL/токенов), чтобы не менять привычные подписи.
     */
    fun legacy(
        id: String,
        ok: Boolean,
        latencyMs: Long,
        message: String,
        nowMs: Long = System.currentTimeMillis(),
        lastSuccessAtMs: Long? = null,
        errorCode: SourceErrorCode = SourceErrorCode.UNKNOWN
    ): SourceHealth {
        val duration = latencyMs.coerceAtLeast(0L)
        val stage = if (ok) {
            SourceStageResult.passed(SourceStage.ENDPOINT, duration)
        } else {
            SourceStageResult.failed(
                SourceStage.ENDPOINT,
                duration,
                SourceFailure(
                    sourceId = id,
                    stage = SourceStage.ENDPOINT,
                    code = errorCode
                )
            )
        }
        val status = if (ok) SourceHealthStatus.HEALTHY else SourceHealthStatus.UNAVAILABLE
        return SourceHealth(
            id = id,
            ok = ok,
            latencyMs = duration,
            message = sanitizeMessage(message),
            status = status,
            stages = listOf(stage),
            lastCheckedAtMs = nowMs,
            lastSuccessAtMs = if (ok) nowMs else lastSuccessAtMs,
            deep = false
        )
    }

    private fun isStructuralIncompatibility(result: SourceStageResult): Boolean {
        val code = result.failure?.code ?: return false
        return when (code) {
            SourceErrorCode.RESPONSE_FORMAT_CHANGED,
            SourceErrorCode.INVALID_MANIFEST -> true
            SourceErrorCode.PARSE_FAILED,
            SourceErrorCode.UNSUPPORTED_FORMAT -> result.stage in CATALOG_STAGES
            else -> false
        }
    }

    private fun pickPrimaryFailure(stages: List<SourceStageResult>): SourceFailure? {
        val failed = stages.filter { it.status == SourceStageStatus.FAILED }
            .mapNotNull { it.failure }
            .filter { it.code !in INCONCLUSIVE_CODES }
        return failed.firstOrNull { it.stage == SourceStage.ENDPOINT }
            ?: failed.firstOrNull { it.stage == SourceStage.SEARCH }
            ?: failed.firstOrNull()
            ?: stages.mapNotNull { it.failure }.firstOrNull()
    }

    private fun pickStructuralFailure(stages: List<SourceStageResult>): SourceFailure? =
        stages.firstOrNull { it.status == SourceStageStatus.FAILED && isStructuralIncompatibility(it) }
            ?.failure

    private fun stageLabel(stage: SourceStage?): String = when (stage) {
        SourceStage.ENDPOINT -> "соединение"
        SourceStage.SEARCH -> "поиск"
        SourceStage.TITLE_MATCH -> "поиск тайтла"
        SourceStage.TRANSLATIONS -> "озвучки"
        SourceStage.EPISODES -> "серии"
        SourceStage.STREAM_RESOLVE -> "получение потока"
        SourceStage.MANIFEST -> "манифест"
        SourceStage.MEDIA_DATA -> "медиаданные"
        SourceStage.PLAYER_OPEN -> "открытие плеера"
        SourceStage.FIRST_FRAME -> "первый кадр"
        null -> "источник"
    }

    private fun codeLabel(code: SourceErrorCode): String = when (code) {
        SourceErrorCode.NETWORK_UNAVAILABLE -> "сеть недоступна"
        SourceErrorCode.DNS_FAILURE -> "DNS не отвечает"
        SourceErrorCode.CONNECTION_TIMEOUT -> "таймаут соединения"
        SourceErrorCode.READ_TIMEOUT -> "таймаут сети"
        SourceErrorCode.HTTP_RATE_LIMIT -> "лимит запросов"
        SourceErrorCode.HTTP_SERVER_ERROR -> "ошибка сервера"
        SourceErrorCode.REGION_RESTRICTED -> "регион ограничен"
        SourceErrorCode.AUTH_REQUIRED -> "нужна авторизация"
        SourceErrorCode.ACCESS_DENIED -> "доступ запрещён"
        SourceErrorCode.TITLE_NOT_FOUND -> "тайтл не найден"
        SourceErrorCode.TRANSLATION_NOT_FOUND -> "озвучки не найдены"
        SourceErrorCode.EPISODE_NOT_FOUND -> "серии не найдены"
        SourceErrorCode.RESPONSE_FORMAT_CHANGED -> "изменился формат ответа"
        SourceErrorCode.PARSE_FAILED -> "ошибка формата"
        SourceErrorCode.STREAM_UNAVAILABLE -> "поток недоступен"
        SourceErrorCode.STREAM_EXPIRED -> "ссылка устарела"
        SourceErrorCode.INVALID_MANIFEST -> "некорректный манифест"
        SourceErrorCode.UNSUPPORTED_FORMAT -> "формат не поддерживается"
        SourceErrorCode.PLAYER_OPEN_FAILED -> "плеер не открылся"
        SourceErrorCode.UNKNOWN -> "неизвестная ошибка"
    }
}
