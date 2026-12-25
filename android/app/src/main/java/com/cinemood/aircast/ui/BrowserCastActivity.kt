package com.cinemood.aircast.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.cinemood.aircast.databinding.ActivityBrowserBinding
import com.cinemood.aircast.service.CastService
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class CapturedStream(
    val url: String,
    val label: String,
    val isHls: Boolean,
    val headers: Map<String, String>
)

class BrowserCastActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_URL = "extra_initial_url"
        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 13; Mi 9 SE) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }

    private lateinit var binding: ActivityBrowserBinding
    private val captured = CopyOnWriteArrayList<CapturedStream>()
    @Volatile
    private var currentPageUrl: String = ""
    @Volatile
    private var currentPageTitle: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWebView()
        setupControls()

        val initialUrl = intent.getStringExtra(EXTRA_INITIAL_URL)
            ?.takeIf { it.isNotBlank() }
            ?: "https://ororo.tv"
        navigateTo(initialUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(binding.webView, true)

        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = CHROME_UA
        }

        binding.webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun onVideoSrc(url: String?) {
                if (url.isNullOrBlank()) return
                if (!url.startsWith("http://") && !url.startsWith("https://")) return
                recordStreamIfMatch(url, emptyMap(), forceAccept = true)
            }
        }, "AirCastSniffer")

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.pbWeb.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                binding.pbWeb.progress = newProgress
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) currentPageTitle = title
            }
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!url.isNullOrBlank()) {
                    currentPageUrl = url
                    binding.etAddress.setText(url)
                    captured.clear()
                    updateCastBar()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!url.isNullOrBlank()) currentPageUrl = url
                injectVideoWatcher(view)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString()
                if (!url.isNullOrBlank()) {
                    recordStreamIfMatch(url, request.requestHeaders.orEmpty(), forceAccept = false)
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
    }

    private fun injectVideoWatcher(view: WebView?) {
        val js = """
            (function() {
                if (window.__aircastHooked) return;
                window.__aircastHooked = true;
                function scan() {
                    try {
                        var els = document.querySelectorAll('video, source');
                        for (var i = 0; i < els.length; i++) {
                            var s = els[i].currentSrc || els[i].src;
                            if (s && s.indexOf('http') === 0) {
                                AirCastSniffer.onVideoSrc(s);
                            }
                        }
                    } catch (e) {}
                }
                setInterval(scan, 1500);
                scan();
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    private fun recordStreamIfMatch(
        url: String,
        reqHeaders: Map<String, String>,
        forceAccept: Boolean
    ) {
        val lower = url.lowercase(Locale.US)
        // Skip obvious non-video assets / chunks
        if (lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".png") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".svg") ||
            lower.endsWith(".woff2") || lower.endsWith(".vtt") || lower.endsWith(".srt") ||
            lower.contains("doubleclick.net") || lower.contains("googlesyndication")
        ) {
            return
        }

        val pathPart = lower.substringBefore('?').substringBefore('#')
        val isHls = pathPart.endsWith(".m3u8") || lower.contains(".m3u8?") || lower.contains("/m3u8")
        val isMp4 = pathPart.endsWith(".mp4") || pathPart.endsWith(".m4v") ||
            pathPart.endsWith(".mov") || pathPart.endsWith(".webm") ||
            lower.contains(".mp4?") || lower.contains("mime=video") ||
            lower.contains("/videoplayback?")

        if (!forceAccept && !isHls && !isMp4) return
        // Ignore individual .ts/.m4s segments if we only want master/mp4
        if (pathPart.endsWith(".ts") || pathPart.endsWith(".m4s")) return

        if (captured.any { it.url == url }) return

        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = reqHeaders["User-Agent"] ?: CHROME_UA
        val ref = reqHeaders["Referer"] ?: currentPageUrl
        if (ref.isNotBlank()) headers["Referer"] = ref
        reqHeaders["Origin"]?.let { headers["Origin"] = it }
        val cookie = try {
            CookieManager.getInstance().getCookie(url)
                ?: CookieManager.getInstance().getCookie(currentPageUrl)
        } catch (_: Exception) {
            null
        }
        if (!cookie.isNullOrBlank()) headers["Cookie"] = cookie

        val uri = try {
            Uri.parse(url)
        } catch (_: Exception) {
            null
        }
        val host = uri?.host ?: "stream"
        val tail = uri?.lastPathSegment?.take(28) ?: "video"
        val tag = if (isHls) "HLS" else "MP4"
        val label = "[$tag] $host / $tail"

        captured.add(0, CapturedStream(url = url, label = label, isHls = isHls, headers = headers))
        runOnUiThread { updateCastBar() }
    }

    private fun updateCastBar() {
        val count = captured.size
        binding.btnCastDetected.isEnabled = count > 0
        binding.btnDownloadDetected.isEnabled = count > 0
        binding.btnCastDetected.text = "На кубик ($count)"
        if (count > 0) {
            binding.tvDetectedHint.text = "Найдено: ${captured.first().label}"
        } else {
            binding.tvDetectedHint.text = "Включите видео на странице — поток перехватится автоматически"
        }
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener {
            if (binding.webView.canGoBack()) binding.webView.goBack() else finish()
        }

        binding.btnGo.setOnClickListener {
            navigateTo(binding.etAddress.text?.toString().orEmpty())
        }

        binding.etAddress.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                navigateTo(binding.etAddress.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }

        binding.btnQuickOroro.setOnClickListener { navigateTo("https://ororo.tv") }
        binding.btnQuickYoutube.setOnClickListener { navigateTo("https://m.youtube.com") }
        binding.btnReload.setOnClickListener { binding.webView.reload() }

        binding.btnCastDetected.setOnClickListener {
            pickAndDispatchStream(downloadOffline = false)
        }

        binding.btnDownloadDetected.setOnClickListener {
            pickAndDispatchStream(downloadOffline = true)
        }
    }

    private fun pickAndDispatchStream(downloadOffline: Boolean) {
        val list = captured.toList()
        if (list.isEmpty()) return
        if (list.size == 1) {
            dispatchStream(list.first(), downloadOffline)
        } else {
            val labels = list.map { it.label }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(if (downloadOffline) "Скачать поток офлайн" else "Отправить поток на кубик")
                .setItems(labels) { _, which -> dispatchStream(list[which], downloadOffline) }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }

    private fun dispatchStream(stream: CapturedStream, downloadOffline: Boolean) {
        binding.webView.evaluateJavascript(
            "document.querySelectorAll('video').forEach(function(v){v.pause();});",
            null
        )

        val headerKeys = ArrayList(stream.headers.keys)
        val headerValues = ArrayList(stream.headers.values)
        val action = if (downloadOffline) {
            CastService.ACTION_DOWNLOAD_CAPTURED
        } else {
            CastService.ACTION_CAST_CAPTURED
        }
        CastService.sendCommand(this, action) {
            putExtra(CastService.EXTRA_URL, stream.url)
            putExtra(CastService.EXTRA_TITLE, currentPageTitle.ifBlank { stream.label })
            putExtra(CastService.EXTRA_IS_HLS, stream.isHls)
            putStringArrayListExtra(CastService.EXTRA_HEADER_KEYS, headerKeys)
            putStringArrayListExtra(CastService.EXTRA_HEADER_VALUES, headerValues)
        }

        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        )
        finish()
    }

    private fun navigateTo(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val url = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        binding.etAddress.setText(url)
        binding.webView.loadUrl(url)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (binding.webView.canGoBack()) {
            binding.webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        binding.webView.destroy()
        super.onDestroy()
    }
}
