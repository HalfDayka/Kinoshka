package hd.kinoshka.app.data.source

import hd.kinoshka.app.data.local.KinoPrefs
import hd.kinoshka.app.util.log.KLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Поиск раздач Rutracker для шита «Торренты» на странице тайтла.
 *
 * Rutracker (в отличие от Rutor) требует логин: без куки `bb_session`
 * `tracker.php` отдаёт форму входа. Поэтому здесь же живут login/logout и
 * персистентность сессии ([attachPrefs] — один раз на старте процесса).
 *
 * Отдача во внешний клиент — magnet-ссылками: прямая `dl.php?t=` требует
 * куки авторизации, которой у внешнего торрент-клиента нет, а magnet работает
 * без неё. Хэш для magnet достаётся со страницы топика (топ-N по сидам,
 * параллельно); если хэш не извлёкся — остаётся только `dl.php`-ссылка
 * (откроется в браузере, где пользователь залогинен).
 *
 * Страницы трекера в кодировке windows-1251 — OkHttp декодирует их по
 * charset из Content-Type, а поисковый запрос кодируется в windows-1251,
 * как это делает сама HTML-форма трекера.
 */
object RutrackerResolver {
    private const val TAG = "RutrackerResolver"
    const val SOURCE_NAME = "Rutracker"

    /**
     * Только официальные зеркала трекера. Сторонние/перепроданные домены
     * не добавлять: они уводят на посторонние сайты.
     */
    val MIRRORS = listOf(
        "https://rutracker.org",
        "https://rutracker.net"
    )

    /** Сообщение для UI, когда вместо страницы трекера отдана Cloudflare-проверка. */
    private const val CLOUDFLARE_LOGIN_HINT =
        "Rutracker требует проверку Cloudflare — откройте вход в WebView и пройдите проверку"

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private const val SEARCH_TTL_MS = 10 * 60 * 1000L
    private const val MAX_RESULTS = 30
    private const val MAGNET_ENRICH_TOP = 10
    private const val MAGNET_CONCURRENCY = 4

    private const val PREFS_USERNAME = "rutracker_username"
    private const val PREFS_COOKIES = "rutracker_cookies"
    private const val PREFS_MIRROR = "rutracker_mirror"

    // ------------------------------------------------------------------
    // Куки и сессия
    // ------------------------------------------------------------------

    private val cookieStore = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val jar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val slot = cookieStore.getOrPut(url.host.lowercase()) { mutableListOf() }
            synchronized(slot) {
                cookies.forEach { fresh ->
                    slot.removeAll { it.name == fresh.name }
                    slot.add(fresh)
                }
            }
            persistSession()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val host = url.host.lowercase()
            val candidates = cookieStore.values.flatMap { slot -> synchronized(slot) { slot.toList() } }
                .filter { it.expiresAt > now && (it.matches(url) || isSharedRutrackerCookie(it, host)) }
            // Одинаковые имена с разных зеркал (bb_session гостя и реальной
            // сессии) нельзя отправлять двумя заголовками: сервер может взять
            // первый, гостевой. Оставляем точное совпадение либо самый свежий.
            return candidates.groupBy { it.name }.mapNotNull { (_, list) ->
                list.firstOrNull { it.matches(url) } ?: list.maxByOrNull { it.expiresAt }
            }
        }
    }

    /**
     * Кука, выставленная одним зеркалом, подходит и остальным: домены разные
     * (org/net), а сессия серверная. Строгий [Cookie.matches] такое режет,
     * поэтому для рутрекерных хостов матчим по вхождению.
     *
     * Куки Cloudflare (`cf_clearance`, `__cf_bm`, `cf_chl_*`) не шарим: они
     * привязаны к конкретному хосту, и чужая clearance только мешает проверке.
     */
    private fun isSharedRutrackerCookie(cookie: Cookie, requestHost: String): Boolean =
        requestHost.contains("rutracker") && cookie.domain.contains("rutracker") &&
            !cookie.name.startsWith("cf_", ignoreCase = true) &&
            !cookie.name.startsWith("__cf", ignoreCase = true)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            // Трекер режется провайдерами по SNI/IP: при настроенном прокси
            // зеркала идут через него (StreamProxyConfig), иначе — напрямую.
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .cookieJar(jar)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile private var prefs: KinoPrefs? = null
    @Volatile private var username: String? = null
    /** UA реального WebView после входа: cf_clearance привязан к нему. */
    @Volatile private var webUserAgent: String? = null

    fun setUserAgent(value: String?) {
        webUserAgent = value?.takeIf { it.isNotBlank() }
    }

    private fun requestUserAgent(): String = webUserAgent ?: USER_AGENT
    @Volatile private var lastWorkingMirror: String? = null
    /** Выбранное пользователем зеркало (null — авто: последнее рабочее, затем список). */
    @Volatile private var selectedMirror: String? = null

    private val searchCache = ConcurrentHashMap<String, Pair<Long, List<AnimeStreamResolver.TorrentLink>>>()

    /** Привязка хранилища + восстановление сессии. Вызывать раз на старте процесса. */
    fun attachPrefs(prefs: KinoPrefs) {
        this.prefs = prefs
        val storedUsername = prefs.getString(PREFS_USERNAME, null)?.takeIf { it.isNotBlank() }
        username = storedUsername
        selectedMirror = prefs.getString(PREFS_MIRROR, null)
            ?.takeIf { it in MIRRORS }
        if (storedUsername == null) {
            // Гостевая сессия тоже имеет bb_session, но «вход выполнен» без
            // подтверждённого ника показывать нельзя. Куки без ника не восстанавливаем.
            prefs.remove(PREFS_COOKIES)?.apply()
            return
        }
        val raw = prefs.getString(PREFS_COOKIES, null) ?: return
        val restored = raw.lines()
            .mapNotNull { line -> restoreCookie(line) }
            .filter { it.expiresAt > System.currentTimeMillis() }
        if (restored.isEmpty()) return
        restored.groupBy { it.domain }.forEach { (domain, cookies) ->
            cookieStore.getOrPut(domain) { mutableListOf() }.addAll(cookies)
        }
        KLog.i(TAG, "session restored for $storedUsername (${restored.size} cookies)")
    }

    /**
     * Вход подтверждён, только если есть сессионная кука И сохранён ник,
     * полученный из tracker.php. Одна bb_session бывает и у гостя — из-за неё
     * UI показывал «вход выполнен», а поиск/подтверждение уходили в цикл.
     */
    fun isLoggedIn(): Boolean = hasSessionCookie() && !username.isNullOrBlank()

    fun savedUsername(): String? = username

    /** Текущее выбранное зеркало; null — авто. */
    fun preferredMirror(): String? = selectedMirror

    /** Пользовательский выбор зеркала; null — вернуть авто-перебор. */
    fun setMirror(mirror: String?) {
        val normalized = mirror?.takeIf { it in MIRRORS }
        selectedMirror = normalized
        if (normalized == null) prefs?.remove(PREFS_MIRROR)?.apply()
        else prefs?.putString(PREFS_MIRROR, normalized)?.apply()
        lastWorkingMirror = null
        searchCache.clear()
    }

    /** Базовый адрес для WebView-входа: всегда .org, дальше — авто-перебор зеркал. */
    fun loginBaseUrl(): String = MIRRORS.first()

    private fun hasSessionCookie(): Boolean {
        val now = System.currentTimeMillis()
        return cookieStore.values.any { slot ->
            synchronized(slot) {
                slot.any { it.name == "bb_session" && it.value.isNotBlank() && it.expiresAt > now }
            }
        }
    }

    private fun persistSession() {
        val p = prefs ?: return
        val now = System.currentTimeMillis()
        val serialized = cookieStore.values
            .flatMap { slot -> synchronized(slot) { slot.toList() } }
            .filter { it.expiresAt > now }
            .joinToString("\n") { "${it.name}=${it.value}; Domain=${it.domain}; Path=${it.path}" }
        if (serialized.isBlank()) {
            p.remove(PREFS_COOKIES)
        } else {
            p.putString(PREFS_COOKIES, serialized)
        }
        p.apply()
    }

    private fun restoreCookie(line: String): Cookie? = runCatching {
        val parts = line.split(";").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val nameValue = parts[0]
        val eq = nameValue.indexOf('=')
        if (eq <= 0) return null
        val domain = parts.firstNotNullOfOrNull { part ->
            part.split("=", limit = 2).takeIf { it.size == 2 && it[0].trim().equals("Domain", ignoreCase = true) }
                ?.let { it[1].trim().trimStart('.') }
        } ?: return null
        val path = parts.firstNotNullOfOrNull { part ->
            part.split("=", limit = 2).takeIf { it.size == 2 && it[0].trim().equals("Path", ignoreCase = true) }
                ?.let { it[1].trim() }
        } ?: "/"
        Cookie.Builder()
            .name(nameValue.substring(0, eq))
            .value(nameValue.substring(eq + 1))
            .domain(domain)
            .path(path)
            .build()
    }.getOrNull()

    // ------------------------------------------------------------------
    // Логин / логаут
    // ------------------------------------------------------------------

    /**
     * Капча Rutracker. `sid` привязан к cookie-сессии, поэтому повторный POST
     * обязан идти с теми же куками и на то же зеркало ([mirror]).
     */
    data class LoginCaptcha(
        val sid: String,
        val image: ByteArray,
        val imageContentType: String? = null,
        val mirror: String? = null,
        /** Имя поля кода: Rutracker генерирует `cap_code_<hash>` на каждой странице. */
        val codeField: String = "cap_code",
    )

    /** Разобранная форма капчи до загрузки картинки (чистая функция, покрыта тестом). */
    data class CaptchaForm(
        val sid: String,
        val imageUrl: String?,
        val codeField: String = "cap_code",
    )

    data class LoginResult(
        val ok: Boolean,
        val message: String,
        /** Не null — вход ждёт код с картинки, см. [loginWithCaptcha]. */
        val captcha: LoginCaptcha? = null,
    )

    /**
     * Вход по логину/паролю. Начинает новую попытку (чистит куки), GET-ом
     * получает форму login.php вместе с cap_sid/картинкой и, если трекер просит
     * капчу, возвращает [LoginResult.captcha] без POST. Иначе сразу POST-ит.
     */
    suspend fun login(login: String, password: String): LoginResult =
        loginInternal(login, password, capCode = null, challenge = null)

    /**
     * Продолжение входа с кодом капчи. Куки между GET капчи и POST не чистятся:
     * cap_sid/session связаны. При неверном коде возвращается свежая капча.
     */
    suspend fun loginWithCaptcha(
        login: String,
        password: String,
        capCode: String,
        challenge: LoginCaptcha,
    ): LoginResult = loginInternal(login, password, capCode, challenge)

    private suspend fun loginInternal(
        login: String,
        password: String,
        capCode: String?,
        challenge: LoginCaptcha?,
    ): LoginResult = withContext(Dispatchers.IO) {
        val u = login.trim()
        if (u.isEmpty() || password.isEmpty()) {
            return@withContext LoginResult(false, "Введите логин и пароль")
        }
        if (challenge != null && capCode.isNullOrBlank()) {
            return@withContext LoginResult(false, "Введите код с картинки", challenge)
        }
        // Новая попытка — чистые куки и неподтверждённый ник. Повтор капчи
        // продолжает живую сессию, поэтому там ничего не чистим.
        if (challenge == null) {
            cookieStore.clear()
            username = null
            prefs?.remove(PREFS_USERNAME)?.apply()
        }

        val mirrorsToTry = challenge?.mirror?.let { listOf(it) } ?: orderedMirrors()
        var captchaSeen = false
        var cloudflareSeen = false
        var networkFailures = 0
        var badCredentials = false
        for (mirror in mirrorsToTry) {
            try {
                if (challenge == null) {
                    // GET обязателен: только страница логина выставляет сессию
                    // и отдаёт cap_sid, к которому привязана картинка.
                    val page = get("$mirror/forum/login.php", referer = "$mirror/forum/")
                        ?: run { networkFailures++; continue }
                    if (isCloudflareChallenge(page)) {
                        // POST на страницу JS-проверки бессмыслен и только
                        // сбрасывает challenge. Пробуем следующее зеркало.
                        cloudflareSeen = true
                        KLog.i(TAG, "login GET hit Cloudflare challenge via $mirror")
                        continue
                    }
                    val form = parseCaptchaForm(page, "$mirror/forum/login.php")
                    if (form != null) {
                        captchaSeen = true
                        KLog.i(TAG, "login captcha required via $mirror")
                        return@withContext LoginResult(
                            false,
                            "Rutracker просит ввести код с картинки",
                            loadCaptcha(mirror, form),
                        )
                    }
                }

                val form = FormBody.Builder()
                    .add("login_username", u)
                    .add("login_password", password)
                    .add("login", "Вход")
                    .apply {
                        if (challenge != null) {
                            if (challenge.sid.isNotBlank()) add("cap_sid", challenge.sid)
                            add(
                                challenge.codeField.takeIf { it.isNotBlank() } ?: "cap_code",
                                capCode!!.trim()
                            )
                        }
                    }
                    .build()
                val loginBody = post("$mirror/forum/login.php", form, referer = "$mirror/forum/login.php")
                    ?: run { networkFailures++; continue }
                if (isCloudflareChallenge(loginBody)) {
                    cloudflareSeen = true
                    KLog.i(TAG, "login POST hit Cloudflare challenge via $mirror")
                    continue
                }
                val freshForm = parseCaptchaForm(loginBody, "$mirror/forum/login.php")
                if (freshForm != null) {
                    // Неверный код (или трекер снова просит капчу) — сразу
                    // показываем новую картинку, не заставляя вводить пароль заново.
                    captchaSeen = true
                    KLog.i(TAG, "login captcha still required via $mirror")
                    return@withContext LoginResult(
                        false,
                        if (challenge != null) "Неверный код с картинки — попробуйте ещё раз"
                        else "Rutracker просит ввести код с картинки",
                        loadCaptcha(mirror, freshForm),
                    )
                }
                if (!hasSessionCookie()) {
                    badCredentials = true
                    cookieStore.clear()
                    continue
                }
                // Сессия есть — проверяем, что трекер её принимает.
                val probe = get("$mirror/forum/tracker.php", referer = "$mirror/forum/")
                if (probe != null && isCloudflareChallenge(probe)) {
                    cloudflareSeen = true
                    KLog.i(TAG, "login probe hit Cloudflare challenge via $mirror")
                    cookieStore.clear()
                    continue
                }
                if (probe != null && !isLoginPage(probe)) {
                    username = u
                    prefs?.putString(PREFS_USERNAME, u)?.apply()
                    persistSession()
                    lastWorkingMirror = mirror
                    searchCache.clear()
                    KLog.i(TAG, "login ok as $u via $mirror (captcha=${challenge != null})")
                    return@withContext LoginResult(true, "Вход выполнен: $u")
                }
                // Кука выставлена, но трекер не принял — чистим и пробуем дальше.
                badCredentials = true
                cookieStore.clear()
            } catch (e: Exception) {
                KLog.w(TAG, "login via $mirror failed: ${e.javaClass.simpleName}")
                networkFailures++
            }
        }
        cookieStore.clear()
        persistSession()
        KLog.w(
            TAG,
            "login failed: captcha=$captchaSeen cloudflare=$cloudflareSeen " +
                "network=$networkFailures badCredentials=$badCredentials mirrors=${mirrorsToTry.size}"
        )
        return@withContext when {
            captchaSeen -> LoginResult(false, "Rutracker требует капчу — попробуйте ещё раз")
            cloudflareSeen -> LoginResult(false, CLOUDFLARE_LOGIN_HINT)
            networkFailures >= mirrorsToTry.size && mirrorsToTry.isNotEmpty() ->
                LoginResult(false, "Нет соединения с Rutracker (зеркала недоступны)")
            badCredentials && challenge != null -> LoginResult(false, "Неверный код с картинки")
            else -> LoginResult(false, "Неверный логин или пароль")
        }
    }

    private data class BinaryResponse(val bytes: ByteArray, val contentType: String?)

    /** Картинка капчи через тот же OkHttp-клиент: важно сохранить cookie-сессию. */
    private fun loadCaptcha(mirror: String, form: CaptchaForm): LoginCaptcha {
        val image = form.imageUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { getBytes(it, referer = "$mirror/forum/login.php") }
        if (image == null) KLog.w(TAG, "captcha image load failed via $mirror")
        return LoginCaptcha(
            sid = form.sid,
            image = image?.bytes ?: ByteArray(0),
            imageContentType = image?.contentType,
            mirror = mirror,
            codeField = form.codeField,
        )
    }

    private fun getBytes(url: String, referer: String?): BinaryResponse? = runCatching {
        val builder = Request.Builder().url(url).header("User-Agent", requestUserAgent())
        referer?.let { builder.header("Referer", it) }
        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                KLog.w(TAG, "GET captcha -> ${response.code}")
                null
            } else {
                BinaryResponse(
                    bytes = response.body.bytes(),
                    contentType = response.header("Content-Type")
                        ?.substringBefore(';')
                        ?.trim()
                        ?.takeIf { it.startsWith("image/", ignoreCase = true) },
                )
            }
        }
    }.onFailure { KLog.w(TAG, "GET captcha failed: ${it.javaClass.simpleName}") }
        .getOrNull()

    /**
     * Чистый разбор формы капчи: hidden cap_sid + картинка captcha.php.
     * Поддерживает разный порядок атрибутов и относительный src.
     */
    fun parseCaptchaForm(html: String, pageUrl: String): CaptchaForm? {
        val inputs = HTML_INPUT_TAG.findAll(html).map { it.value }.toList()
        val codeInput = inputs.firstOrNull { tag ->
            val name = htmlAttr(tag, "name").orEmpty()
            name.equals("cap_code", ignoreCase = true) ||
                name.startsWith("cap_code_", ignoreCase = true)
        }
        val codeField = codeInput?.let { htmlAttr(it, "name") }?.takeIf { it.isNotBlank() } ?: "cap_code"
        val hasCapCode = codeInput != null
        val capSid = inputs.firstNotNullOfOrNull { tag ->
            if (htmlAttr(tag, "name")?.equals("cap_sid", ignoreCase = true) == true) {
                htmlAttr(tag, "value")
            } else {
                null
            }
        }
        val imageTag = HTML_IMG_TAG.findAll(html).map { it.value }.firstOrNull { tag ->
            val src = htmlAttr(tag, "src").orEmpty()
            src.contains("captcha", ignoreCase = true) ||
                src.contains("cap_img", ignoreCase = true) ||
                htmlAttr(tag, "id")?.equals("cap_img", ignoreCase = true) == true
        }
        val imageSrc = imageTag?.let { htmlAttr(it, "src") ?: htmlAttr(it, "data-src") }
        val imageUrl = imageSrc?.let { resolveHtmlUrl(pageUrl, it) }
        val sidFromImage = imageSrc?.let {
            Regex("""[?&]sid=([^&"']+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)
        }
        val sid = capSid ?: sidFromImage
        if (!hasCapCode && imageUrl == null) return null
        return CaptchaForm(sid.orEmpty(), imageUrl, codeField)
    }

    private val HTML_INPUT_TAG = Regex("""<input\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_IMG_TAG = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)

    private fun htmlAttr(tag: String, name: String): String? {
        val match = Regex(
            """(?<![\w-])${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
            RegexOption.IGNORE_CASE
        ).find(tag) ?: return null
        return match.groupValues.drop(1)
            .firstOrNull { it.isNotEmpty() }
            ?.replace("&amp;", "&")
    }

    private fun resolveHtmlUrl(pageUrl: String, raw: String): String? {
        val src = raw.trim().replace("&amp;", "&")
        if (src.isEmpty()) return null
        if (src.startsWith("http://", ignoreCase = true) ||
            src.startsWith("https://", ignoreCase = true)
        ) {
            return src
        }
        if (src.startsWith("//")) return "https:$src"
        return runCatching { pageUrl.toHttpUrlOrNull()?.resolve(src)?.toString() }.getOrNull()
    }


    fun logout() {
        cookieStore.clear()
        username = null
        searchCache.clear()
        prefs?.remove(PREFS_USERNAME)?.remove(PREFS_COOKIES)?.apply()
        KLog.i(TAG, "logout")
    }

    // ------------------------------------------------------------------
    // Вход через WebView (с капчей)
    // ------------------------------------------------------------------

    /**
     * Приём кук, собранных из WebView после ручного входа (там же решается
     * капча, которую POST-логин пройти не может). Куки должны быть с
     * `expiresAt` в будущем — Android-сторона выставляет +365 дней, т.к.
     * CookieManager срок жизни не отдаёт. Сессия не проверяется здесь —
     * это делает [confirmWebSession].
     */
    fun putWebCookies(cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val now = System.currentTimeMillis()
        val valid = cookies.filter { it.expiresAt > now }
        if (valid.isEmpty()) return
        valid.groupBy { it.domain.lowercase() }.forEach { (domain, list) ->
            val slot = cookieStore.getOrPut(domain) { mutableListOf() }
            synchronized(slot) {
                list.forEach { fresh ->
                    slot.removeAll { it.name == fresh.name }
                    slot.add(fresh)
                }
            }
        }
        persistSession()
    }

    /**
     * Проверка сессии, импортированной из WebView через [putWebCookies]:
     * GET tracker.php, без формы входа — успех. Куки при неудаче НЕ чистятся
     * (в отличие от [login]): пользователь дорешивает капчу в том же окне
     * и жмёт проверку повторно без нового ввода логина/пароля.
     */
    suspend fun confirmWebSession(proxyOverride: String? = null): LoginResult = withContext(Dispatchers.IO) {
        val previousProxy = StreamProxyConfig.proxyUrl
        if (proxyOverride != null) StreamProxyConfig.proxyUrl = proxyOverride.ifBlank { null }
        try {
        if (!hasSessionCookie()) {
            return@withContext LoginResult(
                false,
                "Вход ещё не завершён — введите код с картинки (если он есть) и нажмите «Я вошёл»"
            )
        }
        var networkFailures = 0
        var cloudflareSeen = false
        for (mirror in orderedMirrors()) {
            val probe = try {
                get("$mirror/forum/tracker.php", referer = "$mirror/forum/")
            } catch (e: Exception) {
                KLog.w(TAG, "web confirm via $mirror failed: ${e.javaClass.simpleName}")
                networkFailures++
                continue
            } ?: run { networkFailures++; continue }
            if (isCloudflareChallenge(probe)) {
                cloudflareSeen = true
                KLog.i(TAG, "web confirm hit Cloudflare challenge via $mirror")
                continue
            }
            if (isLoginPage(probe)) continue
            val nick = parseUsername(probe)
            // Сессия валидна, но разметку могли не узнать: ник обязателен для
            // isLoggedIn, поэтому используем прежний или нейтральный.
            val confirmedName = nick ?: username ?: "Rutracker"
            username = confirmedName
            prefs?.putString(PREFS_USERNAME, confirmedName)?.apply()
            persistSession()
            lastWorkingMirror = mirror
            searchCache.clear()
            KLog.i(TAG, "web login confirmed as $confirmedName via $mirror (nick=${nick != null})")
            return@withContext LoginResult(true, "Вход выполнен: $confirmedName")
        }
        return@withContext when {
            cloudflareSeen -> LoginResult(false, CLOUDFLARE_LOGIN_HINT)
            networkFailures >= MIRRORS.size ->
                LoginResult(false, "Нет соединения с Rutracker (зеркала недоступны)")
            else -> {
                KLog.w(TAG, "web login not confirmed (network=$networkFailures)")
                LoginResult(
                    false,
                    "Вход ещё не завершён — введите код с картинки (если он есть) и нажмите «Я вошёл»"
                )
            }
        }
        } finally {
            if (proxyOverride != null) StreamProxyConfig.proxyUrl = previousProxy
        }
    }

    /**
     * Ник залогиненного пользователя из HTML трекера: ссылка на свой профиль
     * `profile.php?mode=viewprofile`. null — разметка не узнана (сессия при
     * этом всё равно валидна, ник просто не покажем).
     */
    fun parseUsername(html: String): String? {
        RutrackerNative.parseUsername(html)?.let { return it }
        Regex("""<a[^>]+href="[^"]*profile\.php\?mode=viewprofile[^"]*"[^>]*>([^<]{1,64})</a>""")
            .findAll(html)
            .map { unescapeHtml(it.groupValues[1]).replace(Regex("""\s+"""), " ").trim() }
            .firstOrNull { it.isNotBlank() }
            ?.let { return it }
        Regex(
            """(?:Вы зашли как|Logged in as)[^<]*<a[^>]*>([^<]{1,64})</a>""",
            RegexOption.IGNORE_CASE
        ).find(html)
            ?.let {
                val nick = unescapeHtml(it.groupValues[1]).replace(Regex("""\s+"""), " ").trim()
                if (nick.isNotBlank()) return nick
            }
        return null
    }

    // ------------------------------------------------------------------
    // Проверка доступности (кнопка «Проверить» в настройках прокси)
    // ------------------------------------------------------------------

    data class AccessCheck(val ok: Boolean, val message: String)

    /**
     * Проба зеркал через текущую сетевую конфигурацию (DoH + прокси).
     * Отдельный клиент без cookieJar — гостевые куки не пачкают сессию.
     *
     * @param proxyOverride проверить черновик из поля ввода, не трогая
     * сохранённую настройку (null — использовать сохранённую).
     */
    suspend fun checkAccess(proxyOverride: String? = null): AccessCheck = withContext(Dispatchers.IO) {
        val previous = StreamProxyConfig.proxyUrl
        if (proxyOverride != null) StreamProxyConfig.proxyUrl = proxyOverride.ifBlank { null }
        try {
            for (mirror in orderedMirrors()) {
                val page = probe(mirror) ?: continue
                val via = if (StreamProxyConfig.okHttpProxy(mirror) != null) "через прокси" else "напрямую"
                val state = when {
                    isCloudflareChallenge(page) -> " — требуется проверка Cloudflare"
                    isLoginPage(page) -> " — нужен вход"
                    else -> " — вход выполнен"
                }
                return@withContext AccessCheck(true, "Доступен $via ($mirror)$state")
            }
            AccessCheck(
                false,
                "Нет соединения: зеркала недоступны (${MIRRORS.size} шт.). " +
                    "Если трекер блокирует провайдер — укажите HTTP/SOCKS-прокси выше"
            )
        } finally {
            if (proxyOverride != null) StreamProxyConfig.proxyUrl = previous
        }
    }

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(hd.kinoshka.app.utils.DohFallbackDns)
            .proxySelector(StreamProxySelector())
            .proxyAuthenticator(StreamProxyConfig.okHttpProxyAuthenticator())
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private fun probe(mirror: String): String? = runCatching {
        val request = Request.Builder()
            .url("$mirror/forum/login.php")
            .header("User-Agent", requestUserAgent())
            .header("Referer", "$mirror/forum/")
            .build()
        probeClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val challenge = challengeBody(response)
                if (challenge != null) {
                    KLog.i(TAG, "probe $mirror -> ${response.code} (cloudflare challenge)")
                    challenge
                } else {
                    KLog.w(TAG, "probe $mirror -> ${response.code}")
                    null
                }
            } else {
                response.body.string()
            }
        }
    }.onFailure { KLog.w(TAG, "probe $mirror failed: ${it.javaClass.simpleName}") }
        .getOrNull()

    /** Сервер перестал принимать сессию (трекер отдал форму входа): сбрасываем куки, логин сохраняем. */
    private fun expireSession() {
        cookieStore.clear()
        searchCache.clear()
        prefs?.remove(PREFS_COOKIES)?.apply()
        KLog.i(TAG, "session expired")
    }

    // ------------------------------------------------------------------
    // Поиск
    // ------------------------------------------------------------------

    /** Несколько запросов (название/алиасы): слияние с дедупом по топику, топ — по сидам. */
    suspend fun searchAll(queries: List<String>): List<AnimeStreamResolver.TorrentLink> =
        withContext(Dispatchers.IO) {
            if (!isLoggedIn()) return@withContext emptyList()
            val attempts = queries.map { it.trim() }.filter { it.length >= 2 }.distinct().take(4)
            if (attempts.isEmpty()) return@withContext emptyList()
            val merged = linkedMapOf<String, AnimeStreamResolver.TorrentLink>()
            attempts.forEach { q ->
                search(q).forEach { link ->
                    merged.putIfAbsent(link.torrentUrl ?: link.magnet ?: return@forEach, link)
                }
            }
            merged.values.sortedByDescending { it.seeders }.take(MAX_RESULTS)
        }

    suspend fun search(query: String): List<AnimeStreamResolver.TorrentLink> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.length < 2 || !isLoggedIn()) return@withContext emptyList()
            val cacheKey = q.lowercase()
            searchCache[cacheKey]?.let { (at, cached) ->
                if (System.currentTimeMillis() - at < SEARCH_TTL_MS) return@withContext cached
                searchCache.remove(cacheKey)
            }
            for (mirror in orderedMirrors()) {
                val html = get(
                    "$mirror/forum/tracker.php?nm=${encodeQuery(q)}",
                    referer = "$mirror/forum/"
                ) ?: continue
                if (isCloudflareChallenge(html)) {
                    // Не путать с протухшей сессией: куки не чистим, пробуем
                    // другое зеркало или ждём, пока WebView пройдёт проверку.
                    KLog.i(TAG, "search hit Cloudflare challenge via $mirror")
                    continue
                }
                if (isLoginPage(html)) {
                    expireSession()
                    return@withContext emptyList()
                }
                if (!html.contains("tor-tbl") && !html.contains("hl-tr")) continue
                lastWorkingMirror = mirror
                val rows = parseTrackerPage(html, mirror)
                val enriched = enrichWithMagnets(rows, mirror)
                searchCache[cacheKey] = System.currentTimeMillis() to enriched
                return@withContext enriched
            }
            emptyList()
        }

    private fun orderedMirrors(): List<String> {
        val preferred = selectedMirror
        val last = lastWorkingMirror
        return buildList {
            preferred?.let(::add)
            if (last != null && last != preferred) add(last)
            addAll(MIRRORS)
        }.distinct()
    }

    /**
     * Magnet из страниц топиков (топ по сидам): только magnet работает во
     * внешнем клиенте без авторизации. Остальным строкам остаётся dl.php.
     */
    private suspend fun enrichWithMagnets(
        rows: List<AnimeStreamResolver.TorrentLink>,
        mirror: String
    ): List<AnimeStreamResolver.TorrentLink> = supervisorScope {
        if (rows.isEmpty()) return@supervisorScope rows
        val semaphore = Semaphore(MAGNET_CONCURRENCY)
        val top = rows.sortedByDescending { it.seeders }.take(MAGNET_ENRICH_TOP).toSet()
        val jobs = rows.map { row ->
            if (row.magnet != null || row !in top) {
                null
            } else {
                async(Dispatchers.IO) {
                    semaphore.withPermit { fetchTopicMagnet(row, mirror) }
                }
            }
        }
        rows.mapIndexed { index, row ->
            val magnet = jobs[index]?.let { runCatching { it.await() }.getOrNull() }
            if (magnet != null) row.copy(magnet = magnet) else row
        }
    }

    /** Magnet со страницы топика; null — хэша нет или страница недоступна. */
    private fun fetchTopicMagnet(row: AnimeStreamResolver.TorrentLink, mirror: String): String? {
        val topicId = row.torrentUrl
            ?.let { Regex("""[?&]t=(\d+)""").find(it)?.groupValues?.get(1) }
            ?: return null
        val page = get("$mirror/forum/viewtopic.php?t=$topicId", referer = "$mirror/forum/") ?: return null
        if (isLoginPage(page)) return null
        return Regex("""magnet:\?xt=urn:btih:[a-zA-Z0-9]{32}[^"'\s<]*""").find(page)?.value
    }

    // ------------------------------------------------------------------
    // Парсинг (чистые функции — покрыты unit-тестами)
    // ------------------------------------------------------------------

    /** true — страница формы входа (не залогинен / сессия протухла). */
    fun isLoginPage(html: String): Boolean =
        RutrackerNative.isLoginPage(html)
            ?: (html.contains("name=\"login_username\"") || html.contains("name=\"login_password\""))

    /**
     * true — вместо страницы трекера отдана Cloudflare-проверка (JS-challenge
     * или turnstile). Куки `cf_clearance` такой странице не помогают: её надо
     * пройти в WebView. Без этой проверки challenge принимался за «неверный
     * пароль», «нет соединения» или за гостевую страницу.
     */
    fun isCloudflareChallenge(html: String): Boolean {
        if (html.isBlank()) return false
        // Настоящая страница трекера (таблица раздач или форма входа) — не
        // challenge, даже если Cloudflare вставил в неё JS-детект со словом
        // challenge-platform: иначе реальный вход принимался бы за проверку.
        if (html.contains("tor-tbl") || html.contains("hl-tr") ||
            html.contains("id=\"main_content\"") || isLoginPage(html)
        ) {
            return false
        }
        return CLOUDFLARE_MARKERS.any { html.contains(it, ignoreCase = true) }
    }

    private val CLOUDFLARE_MARKERS = listOf(
        "cf-chl",
        "challenge-platform",
        "challenges.cloudflare.com",
        "cf-turnstile",
        "challenge-stage",
        "just a moment",
        "выполнение проверки безопасности",
        "checking your browser",
        "проверка безопасности",
    )

    fun parseTrackerPage(html: String, baseUrl: String): List<AnimeStreamResolver.TorrentLink> {
        RutrackerNative.parseTrackerPage(html, baseUrl)?.let { return it }
        val base = baseUrl.trimEnd('/')
        val results = linkedMapOf<String, AnimeStreamResolver.TorrentLink>()
        Regex("""<tr[^>]*class="hl-tr"[^>]*>([\s\S]*?)</tr>""")
            .findAll(html)
            .take(MAX_RESULTS)
            .forEach { rowMatch ->
                val row = rowMatch.groupValues[1]
                val topic = Regex(
                    """<a\s+class="tLink"[^>]*href="(?:\./)?viewtopic\.php\?t=(\d+)[^"]*"[^>]*>([\s\S]*?)</a>"""
                ).find(row) ?: return@forEach
                val topicId = topic.groupValues[1]
                val title = unescapeHtml(topic.groupValues[2].replace(Regex("""<[^>]+>"""), " "))
                    .replace(Regex("""\s+"""), " ").trim()
                if (title.isEmpty()) return@forEach

                val size = Regex("""<a[^>]*href="(?:\./)?dl\.php\?t=\d+"[^>]*>([^<]+)</a>""")
                    .find(row)?.groupValues?.get(1)
                    ?.replace("&nbsp;", " ")?.replace(" ", " ")?.trim()
                    ?.takeIf { it.isNotBlank() } ?: "?"
                val seeders = Regex("""seedmed"[^>]*>([^<]*)</""")
                    .find(row)?.groupValues?.get(1)?.filter { it.isDigit() }?.toIntOrNull() ?: 0
                val leechers = Regex("""leechmed"[^>]*>([^<]*)</""")
                    .find(row)?.groupValues?.get(1)?.filter { it.isDigit() }?.toIntOrNull() ?: 0

                val quality = when {
                    title.contains("2160p", ignoreCase = true) || title.contains("4K") -> "4K UHD"
                    title.contains("1080p", ignoreCase = true) -> "1080p"
                    title.contains("720p", ignoreCase = true) -> "720p"
                    title.contains("480p", ignoreCase = true) -> "480p"
                    else -> title.take(35)
                }
                val link = AnimeStreamResolver.TorrentLink(
                    quality = quality,
                    size = size,
                    seeders = seeders,
                    leechers = leechers,
                    magnet = null,
                    torrentUrl = "$base/forum/dl.php?t=$topicId",
                    label = title.take(200),
                    source = SOURCE_NAME,
                    codec = if (AnimeStreamResolver.hasHevcMarker(title)) "HEVC" else null
                )
                results.putIfAbsent("$base/forum/dl.php?t=$topicId", link)
            }
        return results.values.toList()
    }

    fun unescapeHtml(value: String): String {
        var s = value
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        s = Regex("""&#(\d+);""").replace(s) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        return s
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private fun encodeQuery(query: String): String = runCatching {
        java.net.URLEncoder.encode(query, "windows-1251")
    }.getOrElse {
        java.net.URLEncoder.encode(query, "UTF-8")
    }

    private fun isCloudflareStatus(code: Int): Boolean =
        code == 403 || code == 429 || code == 503

    /**
     * Тело Cloudflare-проверки из неуспешного ответа или null, если это
     * обычная HTTP-ошибка. Cloudflare отдаёт JS-challenge с 403/429/503,
     * иногда только с заголовком `cf-mitigated: challenge`.
     */
    private fun challengeBody(response: okhttp3.Response): String? {
        if (!isCloudflareStatus(response.code)) return null
        val body = runCatching { response.body.string() }.getOrDefault("")
        val marked = response.header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true
        return when {
            marked -> body.ifBlank { CLOUDFLARE_SENTINEL }
            isCloudflareChallenge(body) -> body
            else -> null
        }
    }

    private const val CLOUDFLARE_SENTINEL = "cf-chl"

    private fun get(url: String, referer: String? = null): String? = runCatching {
        val builder = Request.Builder().url(url).header("User-Agent", requestUserAgent())
        referer?.let { builder.header("Referer", it) }
        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                val challenge = challengeBody(response)
                if (challenge != null) {
                    KLog.i(TAG, "GET $url -> ${response.code} (cloudflare challenge)")
                    challenge
                } else {
                    KLog.w(TAG, "GET $url -> ${response.code}")
                    null
                }
            } else {
                response.body.string()
            }
        }
    }.onFailure { KLog.w(TAG, "GET $url failed: ${it.javaClass.simpleName}") }
        .getOrNull()

    private fun post(url: String, form: FormBody, referer: String? = null): String? = runCatching {
        val builder = Request.Builder().url(url).post(form).header("User-Agent", requestUserAgent())
        referer?.let {
            builder.header("Referer", it)
            builder.header("Origin", it.substringBefore("/forum/"))
        }
        httpClient.newCall(builder.build()).execute().use { response ->
            response.body.string()
        }
    }.onFailure { KLog.w(TAG, "POST $url failed: ${it.javaClass.simpleName}") }
        .getOrNull()
}
