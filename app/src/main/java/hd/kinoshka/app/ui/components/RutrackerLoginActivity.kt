package hd.kinoshka.app.ui.components

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import hd.kinoshka.app.data.source.RutrackerResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import java.util.concurrent.TimeUnit

/**
 * Единственный экран входа в Rutracker.
 *
 * Cloudflare managed challenge невозможно пройти ни POST-запросом, ни с
 * подделанными заголовками: нужен настоящий браузерный движок с JS/Canvas.
 * Поэтому здесь один полноэкранный WebView без UA-подмены, без прокси и без
 * «нескольких кнопок входа» — пользователь видит обычную страницу login.php,
 * проходит проверку (при необходимости — с VPN) и возвращается в приложение.
 *
 * После появления bb_session куки забираются в RutrackerResolver; User-Agent
 * WebView передаётся резолверу, чтобы cf_clearance был валиден и для OkHttp.
 */
class RutrackerLoginActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private var confirming = false
    private var lastConfirmedCookie: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            // Тема рисует под status bar; без отступа заголовок наезжает на часы.
            val statusBarId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBarHeight = if (statusBarId > 0) {
                resources.getDimensionPixelSize(statusBarId)
            } else {
                0
            }
            setPadding(0, statusBarHeight, 0, 0)
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(8), dp(10))
            setBackgroundColor(Color.parseColor("#141414"))
        }
        val title = TextView(this).apply {
            text = "Вход в Rutracker"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refresh = Button(this).apply {
            text = "Обновить"
            setOnClickListener { loadLoginPage() }
        }
        val close = Button(this).apply {
            text = "Закрыть"
            setOnClickListener { finishCanceled() }
        }
        bar.addView(title)
        bar.addView(refresh)
        bar.addView(close)

        val content = FrameLayout(this)
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }
        progress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER)
        }
        content.addView(webView)
        content.addView(progress)

        root.addView(bar)
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            // UA намеренно не подменяем: Cloudflare привязывает cf_clearance
            // к реальному User-Agent, и подмена ломает проверку.
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                progress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progress.visibility = View.GONE
                tryConfirmSession()
            }

            override fun onReceivedError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    progress.visibility = View.GONE
                    title.text = "Нет соединения — включите VPN и нажмите «Обновить»"
                    title.textSize = 13f
                }
            }
        }

        loadLoginPage()
    }

    private fun loadLoginPage() {
        progress.visibility = View.VISIBLE
        webView.loadUrl(RutrackerResolver.loginBaseUrl() + "/forum/login.php")
    }

    private fun tryConfirmSession() {
        if (confirming) return
        val cookie = CookieManager.getInstance().getCookie("https://rutracker.org")
            ?: CookieManager.getInstance().getCookie("https://rutracker.net")
            ?: return
        if (!cookie.contains("bb_session=")) return
        if (cookie == lastConfirmedCookie) return
        confirming = true
        lastConfirmedCookie = cookie
        lifecycleScope.launch {
            RutrackerResolver.setUserAgent(webView.settings.userAgentString)
            val cookies = collectCookies()
            if (cookies.isNotEmpty()) RutrackerResolver.putWebCookies(cookies)
            val result = withContext(Dispatchers.IO) { RutrackerResolver.confirmWebSession() }
            confirming = false
            if (result.ok) {
                finishWithResult(RutrackerResolver.savedUsername() ?: "Rutracker")
            } else {
                // Не закрываем экран: возможно, Cloudflare ещё проверяет или
                // пользователь не закончил вход. Даём странице обновиться.
                lastConfirmedCookie = null
            }
        }
    }

    private fun collectCookies(): List<Cookie> {
        val manager = CookieManager.getInstance()
        val now = System.currentTimeMillis()
        val expires = now + TimeUnit.DAYS.toMillis(365)
        val hosts = listOf("https://rutracker.org/", "https://rutracker.net/")
        return hosts.flatMap { url ->
            val host = url.removePrefix("https://").removeSuffix("/")
            manager.getCookie(url)
                .orEmpty()
                .split(';')
                .mapNotNull { part ->
                    val name = part.substringBefore('=').trim()
                    val value = part.substringAfter('=', "").trim()
                    if (name.isEmpty() || value.isEmpty()) return@mapNotNull null
                    runCatching {
                        Cookie.Builder()
                            .name(name)
                            .value(value)
                            .domain(host)
                            .path("/")
                            .expiresAt(expires)
                            .apply {
                                secure()
                                if (name.startsWith("bb_") || name == "cf_clearance") httpOnly()
                            }
                            .build()
                    }.getOrNull()
                }
        }
    }

    private fun finishWithResult(username: String) {
        setResult(
            Activity.RESULT_OK,
            Intent().putExtra(EXTRA_USERNAME, username)
        )
        finish()
    }

    private fun finishCanceled() {
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        runCatching {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_USERNAME = "rutracker_username"
    }
}
