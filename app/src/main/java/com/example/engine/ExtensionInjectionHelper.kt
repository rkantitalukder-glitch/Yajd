package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.model.InstalledExtension
import com.example.storage.ExtensionRepository
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

class ExtensionInjectionHelper(
  private val context: Context,
  private val extensionRepo: ExtensionRepository,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val extStorageDir = File(context.filesDir, "user_ext_storage").apply { mkdirs() }
  private val extStores = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

  private val bgContainer = FrameLayout(context)
  private val bgWebViews = ConcurrentHashMap<String, WebView>()
  private val bgReadyFlags = ConcurrentHashMap<String, Boolean>()
  private val pendingBgMessages = ConcurrentHashMap<String, ConcurrentLinkedQueue<PendingBgMessage>>()
  private val offscreenWebViews = ConcurrentHashMap<String, WebView>()
  private val pageWebViewRefs = arrayOfNulls<WeakReference<WebView>>(4)
  private val pageUrlRefs = Array(4) { "about:blank" }
  private val slotUserAgents = Array(4) { "" }
  private var activePopupRef: WeakReference<Pair<String, WebView>>? = null

  private data class PendingBgMessage(
    val slotIndex: Int,
    val reqId: String,
    val msgJson: String,
  )

  private data class PendingDispatch(
    val extId: String,
    val slotIndex: Int,
    val remaining: AtomicInteger,
    val resolved: AtomicBoolean = AtomicBoolean(false),
  )

  private val pendingDispatches = ConcurrentHashMap<String, PendingDispatch>()
  private val resolvedPageReplies = ConcurrentHashMap<String, String>()

  var onExtensionLog: ((slotIndex: Int, message: String) -> Unit)? = null

  fun getBackgroundContainer(): FrameLayout = bgContainer

  fun registerPageWebView(slotIndex: Int, webView: WebView?) {
    if (slotIndex in pageWebViewRefs.indices) {
      pageWebViewRefs[slotIndex] = if (webView != null) WeakReference(webView) else null
      if (webView == null) pageUrlRefs[slotIndex] = "about:blank"
    }
  }

  fun updatePageUrl(slotIndex: Int, url: String) {
    if (slotIndex in pageUrlRefs.indices && url.isNotBlank()) {
      pageUrlRefs[slotIndex] = url
    }
  }

  fun updateSlotUserAgent(slotIndex: Int, userAgent: String) {
    if (slotIndex in slotUserAgents.indices && userAgent.isNotBlank()) {
      slotUserAgents[slotIndex] = userAgent
    }
  }

  fun createPageBridge(): UserExtGlobalPageBridge = UserExtGlobalPageBridge()

  @SuppressLint("SetJavaScriptEnabled")
  fun syncBackgroundRunners() {
    val active =
      extensionRepo.extensions.value.filter {
        it.enabled && (it.backgroundScripts.isNotEmpty() || !it.backgroundPage.isNullOrBlank())
      }
    val activeIds = active.map { it.id }.toSet()

    for (existingId in bgWebViews.keys.toList()) {
      if (existingId !in activeIds) {
        bgReadyFlags.remove(existingId)
        pendingBgMessages.remove(existingId)
        bgWebViews.remove(existingId)?.let { wv ->
          bgContainer.removeView(wv)
          runCatching {
            wv.stopLoading()
            wv.destroy()
          }
        }
        closeOffscreenWebView(existingId)
      }
    }

    for (ext in active) {
      if (bgWebViews.containsKey(ext.id)) continue
      runCatching {
        bgReadyFlags[ext.id] = false
        val wv = createWorkerContextWebView(ext, markBgReadyOnFinish = true)
        bgWebViews[ext.id] = wv
        bgContainer.addView(wv, FrameLayout.LayoutParams(1, 1))

        val shimTag = "<script>${safeInlineScript(buildExtensionShimJs(ext, isBackground = true, slotIndex = -1))}</script>"
        val bgPage = ext.backgroundPage
        val (baseUrl, html) =
          if (!bgPage.isNullOrBlank()) {
            val rawPage =
              extensionRepo.readExtensionFile(ext, bgPage).orEmpty()
                .replace(
                  Regex("<meta[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE),
                  "",
                )
            val headRegex = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
            val headMatch = headRegex.find(rawPage)
            val patched =
              if (headMatch != null) {
                rawPage.replaceRange(headMatch.range, "${headMatch.value}$shimTag")
              } else {
                "$shimTag$rawPage"
              }
            "https://ext-${ext.id}.local/${bgPage.trimStart('/')}" to patched
          } else {
            val scriptsHtml =
              ext.backgroundScripts.joinToString("\n") { rel ->
                val cleanRel = rel.trimStart('/').removePrefix("./")
                val js = extensionRepo.readExtensionFile(ext, cleanRel).orEmpty()
                val looksLikeModule =
                  ext.backgroundModule ||
                    Regex("(?m)^\\s*(?:import\\s+(?:[\\w*{]|['\"])|export\\s+(?:default|const|let|var|function|class|\\{|\\*))")
                      .containsMatchIn(js)
                if (looksLikeModule) {
                  "<script type=\"module\" src=\"https://ext-${ext.id}.local/$cleanRel\"></script>"
                } else {
                  "<script src=\"https://ext-${ext.id}.local/$cleanRel\"></script>"
                }
              }
            val generated =
              """
              <!DOCTYPE html><html><head><meta charset="utf-8">
              $shimTag
              </head><body>
              $scriptsHtml
              </body></html>
              """.trimIndent()
            "https://ext-${ext.id}.local/background.html" to generated
          }

        wv.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
        onExtensionLog?.invoke(0, "[Ext:${ext.name}] Background runtime started")
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createWorkerContextWebView(
    ext: InstalledExtension,
    markBgReadyOnFinish: Boolean = false,
  ): WebView {
    return WebView(context).apply {
      setLayerType(View.LAYER_TYPE_SOFTWARE, null)
      setBackgroundColor(0x00000000)
      if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
        runCatching {
          val workerProfile = ProfileStore.getInstance().getOrCreateProfile("meta_workers")
          WebViewCompat.setProfile(this, workerProfile.name)
        }
      }
      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        cacheMode = WebSettings.LOAD_NO_CACHE
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        javaScriptCanOpenWindowsAutomatically = true
        mediaPlaybackRequiresUserGesture = false
      }
      addJavascriptInterface(UserExtBridge(ext.id), "__UserExtBridge")
      webChromeClient =
        object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
              onExtensionLog?.invoke(
                0,
                "[Ext:${ext.name}] ${consoleMessage.message()} (line ${consoleMessage.lineNumber()})",
              )
            }
            return super.onConsoleMessage(consoleMessage)
          }
        }
      webViewClient =
        object : WebViewClient() {
          override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
          ): WebResourceResponse? {
            return maybeInterceptExtensionResource(request)
          }

          override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            if (markBgReadyOnFinish) {
              view.postDelayed(
                {
                  if (bgWebViews[ext.id] === view && bgReadyFlags[ext.id] != true) {
                    bgReadyFlags[ext.id] = true
                    flushPendingBgMessages(ext.id)
                    onExtensionLog?.invoke(0, "[Ext:${ext.name}] Background ready")
                  }
                },
                80L,
              )
            }
          }

          override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail,
          ): Boolean {
            onExtensionLog?.invoke(
              0,
              "[Ext:${ext.name}] Background worker renderer restarted (didCrash=${detail.didCrash()})",
            )
            bgContainer.post {
              if (bgWebViews[ext.id] === view) {
                bgWebViews.remove(ext.id)
                bgReadyFlags[ext.id] = false
                bgContainer.removeView(view)
                runCatching { view.destroy() }
                syncBackgroundRunners()
              } else if (offscreenWebViews[ext.id] === view) {
                offscreenWebViews.remove(ext.id)
                bgContainer.removeView(view)
                runCatching { view.destroy() }
              }
            }
            return true
          }
        }
    }
  }

  private fun openOffscreenWebView(extId: String, relUrl: String) {
    val ext = extensionRepo.extensions.value.firstOrNull { it.id == extId } ?: return
    bgContainer.post {
      closeOffscreenWebView(extId)
      runCatching {
        val cleanRel = Uri.decode(relUrl.substringAfter("ext-$extId.local/", relUrl)).trimStart('/').removePrefix("./")
        val rawHtml =
          extensionRepo.readExtensionFile(ext, cleanRel).orEmpty()
            .replace(
              Regex("<meta[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE),
              "",
            )
        val shimTag = "<script>${safeInlineScript(buildExtensionShimJs(ext, isBackground = true, slotIndex = -1))}</script>"
        val headRegex = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
        val headMatch = headRegex.find(rawHtml)
        val patched =
          if (headMatch != null) {
            rawHtml.replaceRange(headMatch.range, "${headMatch.value}$shimTag")
          } else {
            "$shimTag$rawHtml"
          }
        val offWv = createWorkerContextWebView(ext)
        offscreenWebViews[extId] = offWv
        bgContainer.addView(offWv, FrameLayout.LayoutParams(1, 1))
        offWv.loadDataWithBaseURL("https://ext-$extId.local/$cleanRel", patched, "text/html", "UTF-8", null)
        onExtensionLog?.invoke(0, "[Ext:${ext.name}] Offscreen document loaded ($cleanRel)")
      }
    }
  }

  private fun closeOffscreenWebView(extId: String) {
    offscreenWebViews.remove(extId)?.let { wv ->
      bgContainer.post {
        bgContainer.removeView(wv)
        runCatching {
          wv.stopLoading()
          wv.destroy()
        }
      }
    }
  }

  fun maybeInterceptExtensionResource(request: WebResourceRequest): WebResourceResponse? {
    val uri = request.url ?: return null
    val host = uri.host?.lowercase(Locale.US) ?: return null
    if (!host.startsWith("ext-") || !host.endsWith(".local")) return null

    val corsHeaders =
      mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
        "Access-Control-Allow-Headers" to "*",
        "Cross-Origin-Resource-Policy" to "cross-origin",
      )
    if (request.method.equals("OPTIONS", ignoreCase = true)) {
      return WebResourceResponse("text/plain", "utf-8", 204, "No Content", corsHeaders, ByteArrayInputStream(ByteArray(0)))
    }

    val extId = host.removePrefix("ext-").removeSuffix(".local")
    val ext = extensionRepo.extensions.value.firstOrNull { it.id.equals(extId, ignoreCase = true) } ?: return null
    val relPath = uri.path?.trimStart('/').orEmpty()
    if (relPath.isBlank()) return null

    val bytes = extensionRepo.readExtensionBytes(ext, relPath) ?: return null
    val mime = guessMimeType(relPath)
    val encoding = if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") "UTF-8" else null
    return WebResourceResponse(mime, encoding, 200, "OK", corsHeaders, ByteArrayInputStream(bytes))
  }

  fun injectMatchingScripts(webView: WebView, url: String, runAt: String, slotIndex: Int) {
    val matches = extensionRepo.matchingRulesForUrl(url, runAtFilter = runAt)
    if (matches.isEmpty()) return

    val groupedByExt = matches.groupBy { it.first }
    for ((ext, rules) in groupedByExt) {
      val cssList = rules.flatMap { it.second.cssFiles }.distinct()
      val jsList = rules.flatMap { it.second.jsFiles }.distinct()
      if (cssList.isEmpty() && jsList.isEmpty()) continue

      val shimAndCss = StringBuilder()
      shimAndCss.append(buildExtensionShimJs(ext, isBackground = false, slotIndex = slotIndex)).append("\n")
      if (cssList.isNotEmpty()) {
        shimAndCss.append("(function(){\n")
        for (cssRel in cssList) {
          val css = extensionRepo.readExtensionFile(ext, cssRel) ?: continue
          val safeCssKey = "${ext.id}_${cssRel}".replace(Regex("[^a-zA-Z0-9_]"), "_")
          shimAndCss.append(
            """
            try {
              if (!document.getElementById('__userExtCss_$safeCssKey')) {
                var s = document.createElement('style');
                s.id = '__userExtCss_$safeCssKey';
                s.textContent = ${JSONObject.quote(css)};
                (document.head || document.documentElement).appendChild(s);
              }
            } catch(e){}
            """.trimIndent()
          ).append("\n")
        }
        shimAndCss.append("})();")
      }
      webView.evaluateJavascript(shimAndCss.toString(), null)

      // Execute each content script directly via evaluateJavascript (never eval()) so strict site CSP
      // without 'unsafe-eval' (e.g. auth.meta.com) cannot block extension scripts, and guard per file
      // so repeated SPA/history callbacks never duplicate polling loops.
      for (jsRel in jsList) {
        val rawJs = extensionRepo.readExtensionFile(ext, jsRel) ?: continue
        val sanitizedJs = rawJs.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        val safeJsKey = "${ext.id}_${jsRel}".replace(Regex("[^a-zA-Z0-9_]"), "_")
        val directScript =
          """
          (function(){
            var runKey = '__userExtRan_$safeJsKey';
            if (window[runKey]) return;
            window[runKey] = true;
            try {
          $sanitizedJs
            } catch(e) {
              try {
                if (window.__UserExtGlobalBridge && window.__UserExtGlobalBridge.logMsg) {
                  window.__UserExtGlobalBridge.logMsg($slotIndex, ${JSONObject.quote(ext.name)}, 'Content script error ($jsRel): ' + (e && e.message || e));
                }
              } catch(_){}
            }
          })();
          """.trimIndent()
        webView.evaluateJavascript(directScript, null)
      }
    }
  }

  fun maybeInterceptSubframeForExtensions(
    request: WebResourceRequest,
    cookieManager: CookieManager,
    slotIndex: Int,
  ): WebResourceResponse? {
    if (request.isForMainFrame) return null
    if (!request.method.equals("GET", ignoreCase = true)) return null
    val url = request.url?.toString().orEmpty()
    val accept = request.requestHeaders["Accept"] ?: request.requestHeaders["accept"] ?: ""
    val lower = url.lowercase(Locale.US)
    val pathOnly = (request.url?.path ?: "").lowercase(Locale.US)

    val isNonDocSubresource =
      pathOnly.endsWith(".js") ||
        pathOnly.endsWith(".mjs") ||
        pathOnly.endsWith(".css") ||
        pathOnly.endsWith(".png") ||
        pathOnly.endsWith(".jpg") ||
        pathOnly.endsWith(".jpeg") ||
        pathOnly.endsWith(".gif") ||
        pathOnly.endsWith(".webp") ||
        pathOnly.endsWith(".svg") ||
        pathOnly.endsWith(".woff") ||
        pathOnly.endsWith(".woff2") ||
        pathOnly.endsWith(".wasm") ||
        pathOnly.contains("/recaptcha/api2/payload") ||
        pathOnly.contains("/recaptcha/enterprise/payload") ||
        pathOnly.contains("/recaptcha/api2/reload") ||
        pathOnly.contains("/recaptcha/enterprise/reload") ||
        pathOnly.contains("/recaptcha/api2/userverify") ||
        pathOnly.contains("/recaptcha/enterprise/userverify") ||
        pathOnly.contains("/recaptcha/api2/clr") ||
        pathOnly.contains("/recaptcha/enterprise/clr") ||
        pathOnly.contains("/recaptcha/api2/replaceimage") ||
        pathOnly.contains("/recaptcha/enterprise/replaceimage") ||
        pathOnly.contains("/recaptcha/api2/log") ||
        pathOnly.contains("/recaptcha/enterprise/log") ||
        pathOnly.contains("/recaptcha/api2/webworker") ||
        pathOnly.contains("/recaptcha/enterprise/webworker")
    if (isNonDocSubresource) return null

    val isDocPath =
      pathOnly.contains("/recaptcha/") ||
        lower.contains("fbsbx.com/captcha") ||
        lower.contains("facebook.com/captcha") ||
        lower.contains("meta.com/captcha") ||
        lower.contains("hcaptcha.com") ||
        lower.contains("challenges.cloudflare.com")
    val looksHtml =
      accept.contains("text/html", ignoreCase = true) ||
        isDocPath
    if (!looksHtml) return null

    val fetchUrl = extensionRepo.rewriteUrlForDnr(url, "sub_frame")
    val allFrameRules =
      (extensionRepo.matchingRulesForUrl(fetchUrl, runAtFilter = null, requireAllFrames = true) +
        extensionRepo.matchingRulesForUrl(url, runAtFilter = null, requireAllFrames = true))
        .distinctBy { it.first.id to it.second }
    if (allFrameRules.isEmpty()) return null

    return runCatching {
      val reqBuilder = Request.Builder().url(fetchUrl)
      var hasUa = false
      var hasLang = false
      var hasAccept = false
      for ((k, v) in request.requestHeaders) {
        if (
          !k.equals("Accept-Encoding", ignoreCase = true) &&
            !k.equals("Host", ignoreCase = true) &&
            !k.equals("Content-Length", ignoreCase = true) &&
            !k.equals("Connection", ignoreCase = true)
        ) {
          if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
          if (k.equals("Accept-Language", ignoreCase = true)) hasLang = true
          if (k.equals("Accept", ignoreCase = true)) hasAccept = true
          runCatching { reqBuilder.header(k, v) }
        }
      }
      if (!hasUa) {
        val fallbackUa =
          slotUserAgents.getOrNull(slotIndex)?.takeIf { it.isNotBlank() }
            ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        reqBuilder.header("User-Agent", fallbackUa)
      }
      if (!hasLang) {
        reqBuilder.header("Accept-Language", "en-US,en;q=0.9")
      }
      if (!hasAccept) {
        reqBuilder.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
      }
      val cookieHeader =
        cookieManager.getCookie(fetchUrl)?.takeIf { it.isNotBlank() }
          ?: cookieManager.getCookie(url)
      if (!cookieHeader.isNullOrBlank()) {
        runCatching { reqBuilder.header("Cookie", cookieHeader) }
      }
      val frameCookieJar =
        object : CookieJar {
          override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val raw = cookieManager.getCookie(url.toString()).orEmpty()
            if (raw.isBlank()) return emptyList()
            return raw.split(";").mapNotNull { part ->
              val trimmed = part.trim()
              val eq = trimmed.indexOf('=')
              if (eq <= 0) return@mapNotNull null
              val name = trimmed.substring(0, eq).trim()
              val value = trimmed.substring(eq + 1).trim()
              if (name.isEmpty()) return@mapNotNull null
              runCatching {
                Cookie.Builder()
                  .name(name)
                  .value(value)
                  .domain(url.host)
                  .path("/")
                  .build()
              }.getOrNull()
            }
          }

          override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val u = url.toString()
            for (c in cookies) {
              runCatching { cookieManager.setCookie(u, c.toString()) }
            }
          }
        }
      NativeHttpClient.client
        .newBuilder()
        .cookieJar(frameCookieJar)
        .build()
        .newCall(reqBuilder.build())
        .execute()
        .use { resp ->
        val finalUrl = resp.request.url.toString()
        for (sc in resp.headers("Set-Cookie")) {
          if (sc.isNotBlank()) {
            cookieManager.setCookie(url, sc)
            if (fetchUrl != url) cookieManager.setCookie(fetchUrl, sc)
            if (finalUrl != fetchUrl && finalUrl != url) cookieManager.setCookie(finalUrl, sc)
          }
        }
        val contentType = resp.header("Content-Type").orEmpty()
        if (!resp.isSuccessful || !contentType.contains("text/html", ignoreCase = true)) {
          if (isDocPath) {
            onExtensionLog?.invoke(
              slotIndex,
              "[ExtFrame] Skipped ${Uri.parse(fetchUrl).path ?: fetchUrl}: HTTP ${resp.code} ($contentType)",
            )
          }
          return@use null
        }
        val rawHtml = resp.body?.string() ?: return@use null
        // Strip meta CSP if present so extension captcha solver scripts & WASM can execute inside iframe
        val html =
          rawHtml.replace(
            Regex("<meta[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE),
            "",
          )

        val startPayload = StringBuilder()
        val idlePayload = StringBuilder()

        for ((ext, rules) in allFrameRules.groupBy { it.first }) {
          val startRules = rules.filter { it.second.runAt == "document_start" }
          val idleRules = rules.filter { it.second.runAt != "document_start" }

          if (startRules.isNotEmpty()) {
            startPayload.append(
              buildSubframeExternalBlock(
                ext = ext,
                cssFiles = startRules.flatMap { it.second.cssFiles }.distinct(),
                jsFiles = startRules.flatMap { it.second.jsFiles }.distinct(),
                slotIndex = slotIndex,
                defer = false,
              )
            )
          }
          if (idleRules.isNotEmpty()) {
            idlePayload.append(
              buildSubframeExternalBlock(
                ext = ext,
                cssFiles = idleRules.flatMap { it.second.cssFiles }.distinct(),
                jsFiles = idleRules.flatMap { it.second.jsFiles }.distinct(),
                slotIndex = slotIndex,
                defer = true,
              )
            )
          }
          onExtensionLog?.invoke(slotIndex, "[Ext:${ext.name}] Active in frame: ${Uri.parse(fetchUrl).path ?: fetchUrl}")
        }

        var modified = html
        if (startPayload.isNotEmpty()) {
          val headRegex = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
          val headMatch = headRegex.find(modified)
          modified =
            if (headMatch != null) {
              modified.replaceRange(headMatch.range, "${headMatch.value}$startPayload")
            } else {
              "$startPayload$modified"
            }
        }
        if (idlePayload.isNotEmpty()) {
          val bodyRegex = Regex("</body\\s*>", RegexOption.IGNORE_CASE)
          val bodyMatch = bodyRegex.findAll(modified).lastOrNull()
          modified =
            if (bodyMatch != null) {
              modified.replaceRange(bodyMatch.range, "$idlePayload${bodyMatch.value}")
            } else {
              "$modified$idlePayload"
            }
        }

        WebResourceResponse(
          "text/html",
          "UTF-8",
          200,
          "OK",
          emptyMap(),
          ByteArrayInputStream(modified.toByteArray(Charsets.UTF_8)),
        )
      }
    }.onFailure { t ->
      onExtensionLog?.invoke(slotIndex, "[ExtFrame] Error loading subframe: ${t.message}")
    }.getOrNull()
  }

  private fun safeInlineScript(js: String): String =
    js.replace("</script", "<\\/script", ignoreCase = true)

  private fun buildSubframeExternalBlock(
    ext: InstalledExtension,
    cssFiles: List<String>,
    jsFiles: List<String>,
    slotIndex: Int,
    defer: Boolean,
  ): String = buildString {
    append("<script>")
    append(safeInlineScript(buildExtensionShimJs(ext, isBackground = false, slotIndex = slotIndex)))
    append("</script>")
    for (cssRel in cssFiles) {
      val cleanCss = cssRel.trimStart('/').removePrefix("./")
      if (cleanCss.isNotBlank()) {
        append("<link rel=\"stylesheet\" href=\"https://ext-${ext.id}.local/$cleanCss\">")
      }
    }
    val deferAttr = if (defer) " defer" else ""
    for (jsRel in jsFiles) {
      val cleanJs = jsRel.trimStart('/').removePrefix("./")
      if (cleanJs.isNotBlank()) {
        val raw = extensionRepo.readExtensionFile(ext, cleanJs).orEmpty()
        val isMod =
          Regex("(?m)^\\s*(?:import\\s+(?:[\\w*{]|['\"])|export\\s+(?:default|const|let|var|function|class|\\{|\\*))")
            .containsMatchIn(raw)
        val typeAttr = if (isMod) " type=\"module\"" else ""
        append("<script$typeAttr$deferAttr src=\"https://ext-${ext.id}.local/$cleanJs\"></script>")
      }
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  fun createPopupWebView(ext: InstalledExtension): WebView {
    return WebView(context).apply {
      setBackgroundColor(0xFF111827.toInt())
      if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
        runCatching {
          val workerProfile = ProfileStore.getInstance().getOrCreateProfile("meta_workers")
          WebViewCompat.setProfile(this, workerProfile.name)
        }
      }
      settings.javaScriptEnabled = true
      settings.domStorageEnabled = true
      settings.cacheMode = WebSettings.LOAD_NO_CACHE
      settings.setSupportZoom(false)
      settings.builtInZoomControls = false
      settings.displayZoomControls = false
      addJavascriptInterface(UserExtBridge(ext.id), "__UserExtBridge")
      webChromeClient =
        object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
              onExtensionLog?.invoke(0, "[Popup:${ext.name}] ${consoleMessage.message()}")
            }
            return super.onConsoleMessage(consoleMessage)
          }
        }
      webViewClient =
        object : WebViewClient() {
          override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
          ): WebResourceResponse? {
            return maybeInterceptExtensionResource(request)
          }

          override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            view.evaluateJavascript(buildExtensionShimJs(ext, isBackground = false, slotIndex = -1), null)
          }
        }
      activePopupRef = WeakReference(ext.id to this)

      val popupRel = ext.popupPath ?: ext.optionsPath ?: "popup.html"
      val rawHtml =
        extensionRepo.readExtensionFile(ext, popupRel).orEmpty()
          .replace(
            Regex("<meta[^>]*http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE),
            "",
          )
      val shimTag = "<script>${safeInlineScript(buildExtensionShimJs(ext, isBackground = false, slotIndex = -1))}</script>"
      val headRegex = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
      val headMatch = headRegex.find(rawHtml)
      val patchedHtml =
        if (headMatch != null) {
          rawHtml.replaceRange(headMatch.range, "${headMatch.value}$shimTag")
        } else {
          "$shimTag$rawHtml"
        }
      val cleanRel = popupRel.trimStart('/').removePrefix("./")
      val baseUrl = "https://ext-${ext.id}.local/$cleanRel"
      loadDataWithBaseURL(baseUrl, patchedHtml, "text/html", "UTF-8", null)
    }
  }

  fun destroyAll() {
    for (wv in bgWebViews.values) {
      runCatching {
        bgContainer.removeView(wv)
        wv.stopLoading()
        wv.destroy()
      }
    }
    bgWebViews.clear()
    for (wv in offscreenWebViews.values) {
      runCatching {
        bgContainer.removeView(wv)
        wv.stopLoading()
        wv.destroy()
      }
    }
    offscreenWebViews.clear()
  }

  private fun getExtStore(extId: String): ConcurrentHashMap<String, String> {
    return extStores.getOrPut(extId) {
      val map = ConcurrentHashMap<String, String>()
      val file = File(extStorageDir, "$extId.json")
      if (file.exists()) {
        runCatching {
          val obj = JSONObject(file.readText(Charsets.UTF_8))
          val it = obj.keys()
          while (it.hasNext()) {
            val k = it.next()
            map[k] = obj.get(k).toString()
          }
        }
      }
      map
    }
  }

  private fun persistExtStore(extId: String, map: ConcurrentHashMap<String, String>) {
    scope.launch {
      runCatching {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        File(extStorageDir, "$extId.json").writeText(obj.toString(), Charsets.UTF_8)
      }
    }
  }

  private fun performStorageGet(extId: String, keysJson: String): String {
    val map = getExtStore(extId)
    val out = JSONObject()
    val trimmed = keysJson.trim()
    if (trimmed == "null" || trimmed.isEmpty()) {
      for ((k, v) in map) runCatching { out.put(k, parseVal(v)) }
      return out.toString()
    }
    val keys = mutableListOf<String>()
    if (trimmed.startsWith("[")) {
      val arr = JSONArray(trimmed)
      for (i in 0 until arr.length()) keys.add(arr.optString(i))
    } else if (trimmed.startsWith("{")) {
      val obj = JSONObject(trimmed)
      val it = obj.keys()
      while (it.hasNext()) {
        val k = it.next()
        keys.add(k)
        out.put(k, obj.get(k))
      }
    } else {
      keys.add(trimmed.trim('"'))
    }
    for (k in keys) {
      map[k]?.let { runCatching { out.put(k, parseVal(it)) } }
    }
    return out.toString()
  }

  private fun performStorageSet(extId: String, objJson: String) {
    val map = getExtStore(extId)
    val obj = runCatching { JSONObject(objJson) }.getOrNull() ?: return
    val changes = JSONObject()
    val it = obj.keys()
    while (it.hasNext()) {
      val k = it.next()
      val v = obj.get(k)
      val oldRaw = map[k]
      val newSerialized = if (v is String) JSONObject.quote(v) else v.toString()
      map[k] = newSerialized
      val changeEntry =
        JSONObject().apply {
          if (oldRaw != null) put("oldValue", parseVal(oldRaw))
          put("newValue", v)
        }
      changes.put(k, changeEntry)
    }
    persistExtStore(extId, map)
    broadcastStorageChanged(extId, changes.toString())
  }

  private fun performStorageRemove(extId: String, keysJson: String) {
    val map = getExtStore(extId)
    val arr = runCatching { JSONArray(keysJson) }.getOrNull() ?: return
    val changes = JSONObject()
    for (i in 0 until arr.length()) {
      val k = arr.optString(i)
      val oldRaw = map.remove(k)
      if (oldRaw != null) {
        changes.put(k, JSONObject().apply { put("oldValue", parseVal(oldRaw)) })
      }
    }
    persistExtStore(extId, map)
    broadcastStorageChanged(extId, changes.toString())
  }

  private fun broadcastToFramesJs(action: String, extId: String, p1: String, p2: String = ""): String {
    return """
      (function(act, eid, a, b){
        if (act === 'storage' && window.__userExtNotifyStorageChanged) window.__userExtNotifyStorageChanged(eid, a);
        if (act === 'resolve' && window.__userExtResolvePageMsg) window.__userExtResolvePageMsg(eid, a, b);
        if (act === 'contentMsg' && window.__userExtDispatchToContent) window.__userExtDispatchToContent(eid, a);
        function relay(win){
          try {
            for (var i = 0; i < win.frames.length; i++) {
              try {
                win.frames[i].postMessage({ __metaExtForward: act, extId: eid, a: a, b: b }, '*');
                relay(win.frames[i]);
              } catch(e){}
            }
          } catch(e){}
        }
        relay(window);
      })(${JSONObject.quote(action)}, ${JSONObject.quote(extId)}, ${JSONObject.quote(p1)}, ${JSONObject.quote(p2)});
    """.trimIndent()
  }

  private fun broadcastStorageChanged(extId: String, changesJson: String) {
    val bgJs =
      "window.__userExtNotifyStorageChanged && window.__userExtNotifyStorageChanged(${JSONObject.quote(extId)}, ${JSONObject.quote(changesJson)});"
    bgWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(bgJs, null) } }
    offscreenWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(bgJs, null) } }
    activePopupRef?.get()?.let { (pExtId, pwv) ->
      if (pExtId == extId) {
        pwv.post { pwv.evaluateJavascript(bgJs, null) }
      }
    }
    val pageJs = broadcastToFramesJs("storage", extId, changesJson)
    for (ref in pageWebViewRefs) {
      val wv = ref?.get() ?: continue
      wv.post { wv.evaluateJavascript(pageJs, null) }
    }
  }

  private fun flushPendingBgMessages(extId: String) {
    val queue = pendingBgMessages[extId] ?: return
    while (true) {
      val item = queue.poll() ?: break
      dispatchMessageToBackground(extId, item.slotIndex, item.reqId, item.msgJson)
    }
  }

  private fun dispatchMessageToBackground(extId: String, slotIndex: Int, reqId: String, msgJson: String) {
    val bgWv = bgWebViews[extId]
    val offWv = offscreenWebViews[extId]
    val isBgReady = bgWv != null && bgReadyFlags[extId] == true
    val hasBgSpec =
      extensionRepo.extensions.value.any {
        it.id == extId && it.enabled && (it.backgroundScripts.isNotEmpty() || !it.backgroundPage.isNullOrBlank())
      }
    if (!isBgReady && offWv == null && (bgWv != null || hasBgSpec)) {
      pendingBgMessages.getOrPut(extId) { ConcurrentLinkedQueue() }
        .add(PendingBgMessage(slotIndex, reqId, msgJson))
      if (bgWv == null) {
        bgContainer.post { syncBackgroundRunners() }
      }
      return
    }
    val targets = mutableListOf<WebView>()
    if (bgWv != null && isBgReady) targets.add(bgWv)
    if (offWv != null) targets.add(offWv)
    if (targets.isEmpty()) {
      resolvePageMessage(extId, slotIndex, reqId, "null")
      return
    }
    pendingDispatches[reqId] = PendingDispatch(extId, slotIndex, AtomicInteger(targets.size))
    val callJs =
      "window.__userExtDispatch && window.__userExtDispatch(${JSONObject.quote(reqId)}, $slotIndex, ${JSONObject.quote(msgJson)});"
    for (target in targets) {
      target.post { target.evaluateJavascript(callJs, null) }
    }
  }

  private fun onWorkerReply(extId: String, slotIndex: Int, reqId: String, replyJson: String) {
    val dispatch = pendingDispatches[reqId]
    if (dispatch == null) {
      if (replyJson != "__NO_HANDLER__") {
        resolvePageMessage(extId, slotIndex, reqId, replyJson)
      }
      return
    }
    if (replyJson == "__NO_HANDLER__") {
      if (dispatch.remaining.decrementAndGet() <= 0 && dispatch.resolved.compareAndSet(false, true)) {
        pendingDispatches.remove(reqId)
        resolvePageMessage(extId, slotIndex, reqId, "null")
      }
    } else if (dispatch.resolved.compareAndSet(false, true)) {
      pendingDispatches.remove(reqId)
      resolvePageMessage(extId, slotIndex, reqId, replyJson)
    }
  }

  private fun resolvePageMessage(extId: String, slotIndex: Int, reqId: String, replyJson: String) {
    if (slotIndex in pageWebViewRefs.indices) {
      if (resolvedPageReplies.size > 500) {
        val it = resolvedPageReplies.keys.iterator()
        var evicted = 0
        while (it.hasNext() && evicted < 150) {
          it.next()
          it.remove()
          evicted++
        }
      }
      resolvedPageReplies[reqId] = replyJson
      val pageJs = broadcastToFramesJs("resolve", extId, reqId, replyJson)
      pageWebViewRefs[slotIndex]?.get()?.let { wv ->
        wv.post { wv.evaluateJavascript(pageJs, null) }
      }
    } else {
      val popJs =
        "window.__userExtResolvePageMsg && window.__userExtResolvePageMsg(${JSONObject.quote(extId)}, ${JSONObject.quote(reqId)}, ${JSONObject.quote(replyJson)});"
      activePopupRef?.get()?.let { (pExtId, pwv) ->
        if (pExtId == extId) {
          pwv.post { pwv.evaluateJavascript(popJs, null) }
        }
      }
      bgWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(popJs, null) } }
      offscreenWebViews[extId]?.let { wv -> wv.post { wv.evaluateJavascript(popJs, null) } }
    }
  }

  inner class UserExtGlobalPageBridge {
    @JavascriptInterface
    fun storageGet(extId: String, keysJson: String): String = performStorageGet(extId, keysJson)

    @JavascriptInterface
    fun storageSet(extId: String, objJson: String) = performStorageSet(extId, objJson)

    @JavascriptInterface
    fun storageRemove(extId: String, keysJson: String) = performStorageRemove(extId, keysJson)

    @JavascriptInterface
    fun sendToBackground(extId: String, slotIndex: Int, reqId: String, msgJson: String) {
      dispatchMessageToBackground(extId, slotIndex, reqId, msgJson)
    }

    @JavascriptInterface
    fun takeReply(reqId: String): String? = resolvedPageReplies.remove(reqId)

    @JavascriptInterface
    fun logMsg(slotIndex: Int, extName: String, msg: String) {
      if (msg.isNotBlank()) {
        onExtensionLog?.invoke(if (slotIndex in 0..3) slotIndex else 0, "[Ext:$extName] $msg")
      }
    }
  }

  inner class UserExtBridge(private val extId: String) {
    @JavascriptInterface
    fun storageGet(keysJson: String): String = performStorageGet(extId, keysJson)

    @JavascriptInterface
    fun storageSet(objJson: String) = performStorageSet(extId, objJson)

    @JavascriptInterface
    fun storageRemove(keysJson: String) = performStorageRemove(extId, keysJson)

    @JavascriptInterface
    fun readAssetText(relPath: String): String {
      val ext = extensionRepo.extensions.value.firstOrNull { it.id == extId } ?: return ""
      return extensionRepo.readExtensionFile(ext, relPath).orEmpty()
    }

    @JavascriptInterface
    fun queryTabs(): String {
      val arr = JSONArray()
      for (i in pageUrlRefs.indices) {
        val url = pageUrlRefs[i]
        arr.put(
          JSONObject().apply {
            put("id", 1000 + i)
            put("windowId", 1)
            put("index", i)
            put("active", i == 0)
            put("url", url)
          }
        )
      }
      return arr.toString()
    }

    @JavascriptInterface
    fun sendToBackground(reqId: String, msgJson: String) {
      dispatchMessageToBackground(extId, -1, reqId, msgJson)
    }

    @JavascriptInterface
    fun replyFromBackground(slotIndex: Int, reqId: String, replyJson: String) {
      onWorkerReply(extId, slotIndex, reqId, replyJson)
    }

    @JavascriptInterface
    fun sendToTab(slotIndex: Int, msgJson: String) {
      val targetWv = pageWebViewRefs.getOrNull(slotIndex)?.get() ?: return
      val js = broadcastToFramesJs("contentMsg", extId, msgJson)
      targetWv.post { targetWv.evaluateJavascript(js, null) }
    }

    @JavascriptInterface
    fun createOffscreen(url: String) {
      openOffscreenWebView(extId, url)
    }

    @JavascriptInterface
    fun closeOffscreen() {
      closeOffscreenWebView(extId)
    }

    @JavascriptInterface
    fun hasOffscreen(): Boolean = offscreenWebViews.containsKey(extId)

    @JavascriptInterface
    fun logMsg(msg: String) {
      val name = extensionRepo.extensions.value.firstOrNull { it.id == extId }?.name ?: extId
      if (msg.isNotBlank()) onExtensionLog?.invoke(0, "[Ext:$name] $msg")
    }

    @JavascriptInterface
    fun nativeFetch(reqId: String, url: String, method: String, headersJson: String, body: String) {
      scope.launch {
        val targetWv = offscreenWebViews[extId] ?: bgWebViews[extId]
        val resultJson =
          try {
            val hMap = mutableMapOf<String, String>()
            val obj = runCatching { JSONObject(headersJson) }.getOrNull()
            if (obj != null) {
              val it = obj.keys()
              while (it.hasNext()) {
                val k = it.next()
                hMap[k] = obj.optString(k)
              }
            }
            val resp = NativeHttpClient.execute(url, method, hMap, body)
            val b64 = Base64.encodeToString(resp.bodyBytes, Base64.NO_WRAP)
            JSONObject()
              .apply {
                put("status", resp.status)
                put("statusText", resp.statusText)
                put("bodyText", resp.bodyText)
                put("bodyBase64", b64)
                put("contentType", resp.headers["content-type"] ?: "application/octet-stream")
                put("headers", JSONObject(resp.headers))
              }
              .toString()
          } catch (t: Throwable) {
            JSONObject().apply { put("error", t.message ?: "Fetch failed") }.toString()
          }
        val evalJs =
          "window.__userExtResolve && window.__userExtResolve(${JSONObject.quote(reqId)}, ${JSONObject.quote(resultJson)});"
        bgWebViews[extId]?.let { it.post { it.evaluateJavascript(evalJs, null) } }
        if (targetWv != null && targetWv !== bgWebViews[extId]) {
          targetWv.post { targetWv.evaluateJavascript(evalJs, null) }
        }
      }
    }
  }

  private fun parseVal(raw: String): Any {
    val t = raw.trim()
    return runCatching {
      when {
        t == "true" -> true
        t == "false" -> false
        t.startsWith("{") -> JSONObject(t)
        t.startsWith("[") -> JSONArray(t)
        t.startsWith("\"") && t.endsWith("\"") -> JSONObject("{\"v\":$t}").getString("v")
        t.toLongOrNull() != null -> t.toLong()
        t.toDoubleOrNull() != null -> t.toDouble()
        else -> t
      }
    }.getOrDefault(t)
  }

  private fun guessMimeType(path: String): String {
    val lower = path.lowercase(Locale.US)
    return when {
      lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
      lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
      lower.endsWith(".css") -> "text/css"
      lower.endsWith(".json") -> "application/json"
      lower.endsWith(".wasm") -> "application/wasm"
      lower.endsWith(".png") -> "image/png"
      lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
      lower.endsWith(".gif") -> "image/gif"
      lower.endsWith(".svg") -> "image/svg+xml"
      lower.endsWith(".webp") -> "image/webp"
      lower.endsWith(".woff2") -> "font/woff2"
      lower.endsWith(".woff") -> "font/woff"
      lower.endsWith(".ttf") -> "font/ttf"
      lower.endsWith(".txt") -> "text/plain"
      else -> "application/octet-stream"
    }
  }

  private fun buildExtensionShimJs(
    ext: InstalledExtension,
    isBackground: Boolean,
    slotIndex: Int,
  ): String {
    val extId = ext.id
    val safeSuffix = extId.replace("-", "_")
    val manifestObj =
      JSONObject().apply {
        put("manifest_version", 3)
        put("name", ext.name)
        put("version", ext.version)
        put("description", ext.description)
      }

    return """
      (function(){
        var EXT_ID = ${JSONObject.quote(extId)};
        var EXT_NAME = ${JSONObject.quote(ext.name)};
        var EXT_VER = ${JSONObject.quote(ext.version)};
        var SLOT_IDX = $slotIndex;
        if (window['__userExtShim_' + EXT_ID]) return;
        window['__userExtShim_' + EXT_ID] = true;

        var B = window.__UserExtBridge;
        var G = window.__UserExtGlobalBridge;

        if (!window['__userExtErrHook_' + EXT_ID]) {
          window['__userExtErrHook_' + EXT_ID] = true;
          var reportErr = function(msg) {
            try {
              if (B && B.logMsg) B.logMsg(String(msg));
              else if (G && G.logMsg) G.logMsg(SLOT_IDX, EXT_NAME, String(msg));
            } catch(e){}
          };
          window.addEventListener('error', function(ev) {
            if (ev && ev.message) reportErr('JS error: ' + ev.message);
          });
          window.addEventListener('unhandledrejection', function(ev) {
            var reason = ev && ev.reason;
            if (reason) reportErr('Promise error: ' + (reason.message || reason));
          });
        }

        var listeners = [];
        var portListeners = [];
        var installedListeners = [];
        var storageListeners = [];
        var alarmListeners = [];
        var pendingFetch = {};
        var pendingMsgs = {};
        var memSessionStore = {};
        var seq = 1;

        var prevResolvePage = window.__userExtResolvePageMsg;
        window.__userExtResolvePageMsg = function(targetExtId, reqId, replyJson) {
          if (targetExtId === EXT_ID && pendingMsgs[reqId]) {
            var cb = pendingMsgs[reqId];
            delete pendingMsgs[reqId];
            try {
              var parsed = (replyJson === undefined || replyJson === '' || replyJson === 'null') ? undefined : JSON.parse(replyJson);
              cb(parsed);
            } catch(e){ cb(undefined); }
            return;
          }
          if (typeof prevResolvePage === 'function') prevResolvePage(targetExtId, reqId, replyJson);
        };

        var prevStorageChanged = window.__userExtNotifyStorageChanged;
        window.__userExtNotifyStorageChanged = function(targetExtId, changesJson) {
          if (targetExtId === EXT_ID) {
            try {
              var ch = JSON.parse(changesJson || '{}');
              for (var i = 0; i < storageListeners.length; i++) {
                try { storageListeners[i](ch, 'local'); } catch(e){}
              }
            } catch(e){}
          }
          if (typeof prevStorageChanged === 'function') prevStorageChanged(targetExtId, changesJson);
        };

        var prevDispatchContent = window.__userExtDispatchToContent;
        window.__userExtDispatchToContent = function(targetExtId, msgJson) {
          if (targetExtId === EXT_ID) {
            try {
              var msg = JSON.parse(msgJson || '{}');
              for (var i = 0; i < listeners.length; i++) {
                try { listeners[i](msg, { id: EXT_ID }, function(){}); } catch(e){}
              }
            } catch(e){}
          }
          if (typeof prevDispatchContent === 'function') prevDispatchContent(targetExtId, msgJson);
        };

        if (!window['__metaExtMsgRelay_' + EXT_ID]) {
          window['__metaExtMsgRelay_' + EXT_ID] = true;
          window.addEventListener('message', function(ev) {
            var d = ev && ev.data;
            if (!d || !d.__metaExtForward || d.extId !== EXT_ID) return;
            if (d.__metaExtForward === 'resolve' && pendingMsgs[d.a]) {
              var cb = pendingMsgs[d.a];
              delete pendingMsgs[d.a];
              try {
                var parsed = (d.b === undefined || d.b === '' || d.b === 'null') ? undefined : JSON.parse(d.b);
                cb(parsed);
              } catch(e){ cb(undefined); }
            } else if (d.__metaExtForward === 'storage') {
              try {
                var ch = JSON.parse(d.a || '{}');
                for (var i = 0; i < storageListeners.length; i++) {
                  try { storageListeners[i](ch, 'local'); } catch(e){}
                }
              } catch(e){}
            } else if (d.__metaExtForward === 'contentMsg') {
              try {
                var cm = JSON.parse(d.a || '{}');
                for (var j = 0; j < listeners.length; j++) {
                  try { listeners[j](cm, { id: EXT_ID }, function(){}); } catch(e){}
                }
              } catch(e){}
            }
            for (var k = 0; k < window.frames.length; k++) {
              try { window.frames[k].postMessage(d, '*'); } catch(e){}
            }
          });
        }

        window.__userExtResolve = function(id, json) {
          var cb = pendingFetch[id];
          if (!cb) return;
          delete pendingFetch[id];
          var d = JSON.parse(json);
          if (d.error) cb.reject(new Error(d.error));
          else cb.resolve(d);
        };

        window.__userExtDispatch = function(reqId, fromSlot, msgJson, retryAttempt) {
          var msg = JSON.parse(msgJson || "{}");
          var replied = false;
          var sendResponse = function(reply) {
            if (replied) return;
            replied = true;
            if (B && typeof B.replyFromBackground === 'function') {
              var outJson = reply === undefined ? 'null' : JSON.stringify(reply);
              B.replyFromBackground(Number(fromSlot), String(reqId), outJson);
            }
          };
          if (listeners.length === 0 && !retryAttempt) {
            setTimeout(function() {
              window.__userExtDispatch(reqId, fromSlot, msgJson, true);
            }, 150);
            return;
          }
          var anyAsync = false;
          var promises = [];
          for (var i = 0; i < listeners.length; i++) {
            try {
              var r = listeners[i](msg, { id: EXT_ID, tab: { id: Number(fromSlot) >= 0 ? Number(fromSlot) + 1000 : 1000 } }, sendResponse);
              if (r === true) {
                anyAsync = true;
              } else if (r && typeof r.then === 'function') {
                anyAsync = true;
                promises.push(Promise.resolve(r).then(function(val){
                  if (val !== undefined && !replied) sendResponse(val);
                }, function(){}));
              }
            } catch(e){
              if (B && B.logMsg) B.logMsg('onMessage err: ' + (e && e.message || e));
            }
          }
          if (promises.length > 0) {
            Promise.all(promises).then(function(){
              if (!replied) {
                replied = true;
                if (B && B.replyFromBackground) B.replyFromBackground(Number(fromSlot), String(reqId), '__NO_HANDLER__');
              }
            });
          } else if (!anyAsync && !replied) {
            replied = true;
            if (B && B.replyFromBackground) {
              B.replyFromBackground(Number(fromSlot), String(reqId), '__NO_HANDLER__');
            }
          }
        };

        if (${if (isBackground) "true" else "false"} && typeof window.importScripts !== 'function') {
          window.importScripts = function() {
            for (var i = 0; i < arguments.length; i++) {
              var p = String(arguments[i] || '');
              var u = p.indexOf('://') >= 0 ? p : ('https://ext-' + EXT_ID + '.local/' + p.replace(/^\/+/, ''));
              var xhr = new XMLHttpRequest();
              xhr.open('GET', u, false);
              xhr.send(null);
              if (xhr.status >= 200 && xhr.status < 400 && xhr.responseText) {
                (0, eval)(xhr.responseText);
              }
            }
          };
        }

        if (typeof window.Worker === 'function' && location.origin !== ('https://ext-' + EXT_ID + '.local')) {
          var OrigWorker = window.Worker;
          window.Worker = function(scriptURL, options) {
            var u = typeof scriptURL === 'string' ? scriptURL : String(scriptURL || '');
            if (u.indexOf('https://ext-' + EXT_ID + '.local/') === 0) {
              try {
                var xhr = new XMLHttpRequest();
                xhr.open('GET', u, false);
                xhr.send(null);
                if (xhr.status >= 200 && xhr.status < 400 && xhr.responseText) {
                  var blobUrl = URL.createObjectURL(new Blob([xhr.responseText], { type: 'application/javascript' }));
                  return new OrigWorker(blobUrl, options);
                }
              } catch(e){}
            }
            return new OrigWorker(scriptURL, options);
          };
          window.Worker.prototype = OrigWorker.prototype;
        }

        if (${if (isBackground) "true" else "false"} && B) {
          self.clients = self.clients || {
            matchAll: function(){ return Promise.resolve([]); },
            claim: function(){ return Promise.resolve(); }
          };
          self.skipWaiting = self.skipWaiting || function(){ return Promise.resolve(); };

          var extractHeadersObj = function(hdrs) {
            var out = {};
            if (!hdrs) return out;
            try {
              if (typeof Headers !== 'undefined' && hdrs instanceof Headers) {
                hdrs.forEach(function(v, k){ out[k] = v; });
              } else if (Array.isArray(hdrs)) {
                for (var i = 0; i < hdrs.length; i++) {
                  if (hdrs[i] && hdrs[i].length >= 2) out[hdrs[i][0]] = hdrs[i][1];
                }
              } else if (typeof hdrs === 'object') {
                var ks = Object.keys(hdrs);
                for (var j = 0; j < ks.length; j++) out[ks[j]] = hdrs[ks[j]];
              }
            } catch(e){}
            return out;
          };

          var origFetch = window.fetch;
          window.fetch = function(url, init) {
            var u = typeof url === 'string' ? url : (url && url.url) || '';
            if (!u.startsWith('http') || u.startsWith('https://ext-' + EXT_ID + '.local/')) {
              return origFetch(url, init);
            }
            return new Promise(function(res, rej) {
              var id = 'uf_${safeSuffix}_' + (seq++);
              pendingFetch[id] = {
                resolve: function(r) {
                  var toBytes = function() {
                    var bin = atob(r.bodyBase64 || '');
                    var arr = new Uint8Array(bin.length);
                    for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                    return arr;
                  };
                  var respHeaders = r.headers || {};
                  res({
                    ok: r.status >= 200 && r.status < 300,
                    status: r.status,
                    statusText: r.statusText || '',
                    url: u,
                    headers: { get: function(name){ return respHeaders[String(name || '').toLowerCase()] || null; } },
                    text: function(){
                      if (r.bodyText) return Promise.resolve(r.bodyText);
                      try { return Promise.resolve(new TextDecoder('utf-8').decode(toBytes())); } catch(e){ return Promise.resolve(''); }
                    },
                    json: function(){
                      var txt = r.bodyText || new TextDecoder('utf-8').decode(toBytes());
                      return Promise.resolve(JSON.parse(txt));
                    },
                    arrayBuffer: function(){ return Promise.resolve(toBytes().buffer); },
                    blob: function(){ return Promise.resolve(new Blob([toBytes()], { type: r.contentType || 'application/octet-stream' })); }
                  });
                },
                reject: rej
              };
              var bodyStr = '';
              if (init && init.body !== undefined && init.body !== null) {
                bodyStr = typeof init.body === 'string' ? init.body : String(init.body);
              }
              B.nativeFetch(id, u, (init && init.method) || 'GET', JSON.stringify(extractHeadersObj(init && init.headers)), bodyStr);
            });
          };
        }

        function doStorageGet(keys, cb) {
          var r = {};
          try {
            var kArg = keys == null ? 'null' : JSON.stringify(typeof keys === 'string' ? [keys] : keys);
            var raw = B ? B.storageGet(kArg) : (G ? G.storageGet(EXT_ID, kArg) : '{}');
            r = JSON.parse(raw || '{}');
          } catch(e){}
          if (typeof cb === 'function') setTimeout(function(){ cb(r); }, 0);
          return Promise.resolve(r);
        }

        function doStorageSet(obj, cb) {
          try {
            var payload = JSON.stringify(obj || {});
            if (B) B.storageSet(payload);
            else if (G) G.storageSet(EXT_ID, payload);
          } catch(e){}
          if (typeof cb === 'function') setTimeout(function(){ cb(); }, 0);
          return Promise.resolve();
        }

        function doStorageRemove(keys, cb) {
          try {
            var arr = JSON.stringify(Array.isArray(keys) ? keys : [keys]);
            if (B) B.storageRemove(arr);
            else if (G) G.storageRemove(EXT_ID, arr);
          } catch(e){}
          if (typeof cb === 'function') setTimeout(function(){ cb(); }, 0);
          return Promise.resolve();
        }

        var storageArea = {
          get: doStorageGet,
          set: doStorageSet,
          remove: doStorageRemove,
          clear: function(cb){ if (typeof cb === 'function') cb(); return Promise.resolve(); }
        };

        var sessionArea = {
          get: function(keys, cb) {
            var r = {};
            if (keys == null) r = Object.assign({}, memSessionStore);
            else if (typeof keys === 'string') { if (keys in memSessionStore) r[keys] = memSessionStore[keys]; }
            else if (Array.isArray(keys)) keys.forEach(function(k){ if (k in memSessionStore) r[k] = memSessionStore[k]; });
            else if (typeof keys === 'object') Object.keys(keys).forEach(function(k){ r[k] = (k in memSessionStore) ? memSessionStore[k] : keys[k]; });
            if (typeof cb === 'function') setTimeout(function(){ cb(r); }, 0);
            return Promise.resolve(r);
          },
          set: function(obj, cb) {
            Object.assign(memSessionStore, obj || {});
            if (typeof cb === 'function') setTimeout(function(){ cb(); }, 0);
            return Promise.resolve();
          },
          remove: function(keys, cb) {
            (Array.isArray(keys) ? keys : [keys]).forEach(function(k){ delete memSessionStore[k]; });
            if (typeof cb === 'function') setTimeout(function(){ cb(); }, 0);
            return Promise.resolve();
          },
          clear: function(cb) { memSessionStore = {}; if (typeof cb === 'function') cb(); return Promise.resolve(); }
        };

        function sendMsgImpl(a, b, c) {
          var msg = a;
          var cb = typeof b === 'function' ? b : (typeof c === 'function' ? c : undefined);
          if (typeof a === 'string' && arguments.length >= 2 && typeof b !== 'function') {
            msg = b;
            cb = typeof c === 'function' ? c : undefined;
          }
          var reqId = 'm_${safeSuffix}_' + (seq++);
          return new Promise(function(resolve) {
            var done = false;
            var pollTimer = null;
            var finish = function(val) {
              if (done) return;
              done = true;
              if (pollTimer !== null) {
                clearInterval(pollTimer);
                pollTimer = null;
              }
              resolve(val);
              if (typeof cb === 'function') {
                try { cb(val); } catch(e){}
              }
            };
            pendingMsgs[reqId] = finish;
            if (G && typeof G.takeReply === 'function') {
              pollTimer = setInterval(function() {
                if (done) {
                  clearInterval(pollTimer);
                  pollTimer = null;
                  return;
                }
                try {
                  var rep = G.takeReply(reqId);
                  if (rep !== null && rep !== undefined) {
                    window.__userExtResolvePageMsg(EXT_ID, reqId, String(rep));
                  }
                } catch(e){}
              }, 40);
            }
            setTimeout(function(){
              if (pendingMsgs[reqId]) {
                delete pendingMsgs[reqId];
                finish(undefined);
              }
            }, 45000);

            if (G && typeof G.sendToBackground === 'function') {
              G.sendToBackground(EXT_ID, SLOT_IDX, reqId, JSON.stringify(msg === undefined ? {} : msg));
            } else if (B && typeof B.sendToBackground === 'function') {
              B.sendToBackground(reqId, JSON.stringify(msg === undefined ? {} : msg));
            } else {
              finish(undefined);
            }
          });
        }

        function noopEvent() {
          return { addListener: function(){}, removeListener: function(){}, hasListener: function(){ return false; } };
        }

        window.chrome = window.chrome || {};
        if (!window.chrome.runtime || !window.chrome.runtime.__isMetaExtShim) {
          window.chrome.runtime = {
            __isMetaExtShim: true,
            id: EXT_ID,
            lastError: null,
            getURL: function(p) { return 'https://ext-' + EXT_ID + '.local/' + String(p || '').replace(/^\/+/, ''); },
            getManifest: function() { return ${manifestObj.toString()}; },
            onMessage: { addListener: function(fn){ if (typeof fn === 'function') listeners.push(fn); }, removeListener: function(){} },
            onConnect: { addListener: function(fn){ if (typeof fn === 'function') portListeners.push(fn); }, removeListener: function(){} },
            onInstalled: {
              addListener: function(fn) {
                if (typeof fn === 'function') {
                  installedListeners.push(fn);
                  if (${if (isBackground) "true" else "false"}) {
                    setTimeout(function(){
                      try {
                        doStorageGet(null, function(st){
                          var keys = st ? Object.keys(st) : [];
                          var hasOtherKeys = keys.some(function(k){ return k !== '__extInstalledVer'; });
                          if (!st || st.__extInstalledVer !== EXT_VER || !hasOtherKeys) {
                            Promise.resolve(fn({ reason: 'install' })).then(function(){
                              doStorageSet({ __extInstalledVer: EXT_VER });
                            }, function(){});
                          }
                        });
                      } catch(e){}
                    }, 15);
                  }
                }
              },
              removeListener: function(){}
            },
            onStartup: noopEvent(),
            connect: function(opts) {
              var pListeners = [];
              return {
                name: (opts && opts.name) || 'port',
                postMessage: function(m){ sendMsgImpl(m).catch(function(){}); },
                onMessage: { addListener: function(fn){ pListeners.push(fn); }, removeListener: function(){} },
                onDisconnect: noopEvent(),
                disconnect: function(){}
              };
            },
            sendMessage: sendMsgImpl
          };
        }

        if (!window.chrome.storage || !window.chrome.storage.__isMetaExtShim) {
          window.chrome.storage = {
            __isMetaExtShim: true,
            local: storageArea,
            sync: storageArea,
            managed: storageArea,
            session: sessionArea,
            onChanged: {
              addListener: function(fn){ if (typeof fn === 'function') storageListeners.push(fn); },
              removeListener: function(){}
            }
          };
        }

        window.chrome.tabs = window.chrome.tabs || {
          query: function(q, cb){
            var arr = [{ id: 1000, active: true, url: location.href }];
            try {
              if (B && typeof B.queryTabs === 'function') {
                var raw = JSON.parse(B.queryTabs() || '[]');
                if (Array.isArray(raw) && raw.length > 0) arr = raw;
              }
            } catch(e){}
            if (typeof cb === 'function') cb(arr);
            return Promise.resolve(arr);
          },
          get: function(tabId, cb){
            var t = { id: Number(tabId) || 1000, active: true, url: location.href };
            if (typeof cb === 'function') cb(t);
            return Promise.resolve(t);
          },
          sendMessage: function(tabId, msg, optsOrCb, maybeCb){
            var sIdx = Number(tabId) >= 1000 ? (Number(tabId) - 1000) % 4 : 0;
            if (B && typeof B.sendToTab === 'function') B.sendToTab(sIdx, JSON.stringify(msg || {}));
            var cb = typeof optsOrCb === 'function' ? optsOrCb : (typeof maybeCb === 'function' ? maybeCb : null);
            if (cb) cb({});
            return Promise.resolve({});
          },
          create: function(opts, cb){ var t = { id: 1000, url: (opts && opts.url) || 'about:blank', active: true }; if (cb) cb(t); return Promise.resolve(t); },
          update: function(id, opts, cb){ var t = { id: id || 1000, url: (opts && opts.url) || location.href, active: true }; if (cb) cb(t); return Promise.resolve(t); },
          remove: function(id, cb){ if (cb) cb(); return Promise.resolve(); },
          reload: function(id, opts, cb){ if (typeof opts === 'function') cb = opts; if (cb) cb(); return Promise.resolve(); },
          onUpdated: noopEvent(),
          onRemoved: noopEvent(),
          onCreated: noopEvent(),
          onActivated: noopEvent()
        };

        window.chrome.offscreen = window.chrome.offscreen || {
          Reason: { DOM_PARSER: 'DOM_PARSER', DOM_SCRAPING: 'DOM_SCRAPING', AUDIO_PLAYBACK: 'AUDIO_PLAYBACK', BLOBS: 'BLOBS', WORKERS: 'WORKERS' },
          hasDocument: function(cb){
            var has = B && B.hasOffscreen ? Boolean(B.hasOffscreen()) : false;
            if (typeof cb === 'function') cb(has);
            return Promise.resolve(has);
          },
          createDocument: function(opts, cb){
            if (B && B.createOffscreen && opts && opts.url) B.createOffscreen(String(opts.url));
            return new Promise(function(resolve){
              setTimeout(function(){ if (typeof cb === 'function') cb(); resolve(); }, 120);
            });
          },
          closeDocument: function(cb){
            if (B && B.closeOffscreen) B.closeOffscreen();
            if (typeof cb === 'function') cb();
            return Promise.resolve();
          }
        };

        var actionApi = {
          setBadgeText: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          setBadgeBackgroundColor: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          setBadgeTextColor: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          setIcon: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          setTitle: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          getBadgeText: function(o, cb){ if (cb) cb(''); return Promise.resolve(''); },
          enable: function(id, cb){ if (cb) cb(); return Promise.resolve(); },
          disable: function(id, cb){ if (cb) cb(); return Promise.resolve(); },
          onClicked: noopEvent()
        };
        window.chrome.action = window.chrome.action || actionApi;
        window.chrome.browserAction = window.chrome.browserAction || actionApi;

        window.chrome.alarms = window.chrome.alarms || {
          create: function(){},
          get: function(n, cb){ if (cb) cb(null); return Promise.resolve(null); },
          getAll: function(cb){ if (cb) cb([]); return Promise.resolve([]); },
          clear: function(n, cb){ if (cb) cb(true); return Promise.resolve(true); },
          clearAll: function(cb){ if (cb) cb(true); return Promise.resolve(true); },
          onAlarm: { addListener: function(fn){ alarmListeners.push(fn); }, removeListener: function(){} }
        };

        window.chrome.scripting = window.chrome.scripting || {
          executeScript: function(o, cb){ if (cb) cb([]); return Promise.resolve([]); },
          insertCSS: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          registerContentScripts: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          getRegisteredContentScripts: function(o, cb){ if (typeof o === 'function') cb = o; if (cb) cb([]); return Promise.resolve([]); },
          unregisterContentScripts: function(o, cb){ if (cb) cb(); return Promise.resolve(); }
        };

        window.chrome.windows = window.chrome.windows || {
          getCurrent: function(cb){ var w = { id: 1, focused: true }; if (cb) cb(w); return Promise.resolve(w); },
          getLastFocused: function(cb){ var w = { id: 1, focused: true }; if (cb) cb(w); return Promise.resolve(w); },
          getAll: function(o, cb){ if (typeof o === 'function') cb = o; var a = [{ id: 1, focused: true }]; if (cb) cb(a); return Promise.resolve(a); },
          onFocusChanged: noopEvent()
        };

        window.chrome.permissions = window.chrome.permissions || {
          contains: function(p, cb){ if (cb) cb(true); return Promise.resolve(true); },
          request: function(p, cb){ if (cb) cb(true); return Promise.resolve(true); },
          getAll: function(cb){ var r = { origins: ['<all_urls>'], permissions: ['storage'] }; if (cb) cb(r); return Promise.resolve(r); },
          remove: function(p, cb){ if (cb) cb(true); return Promise.resolve(true); }
        };

        window.chrome.notifications = window.chrome.notifications || {
          create: function(a, b, cb){ if (typeof b === 'function') cb = b; if (cb) cb('n1'); return Promise.resolve('n1'); },
          clear: function(id, cb){ if (cb) cb(true); return Promise.resolve(true); },
          onClicked: noopEvent()
        };

        window.chrome.contextMenus = window.chrome.contextMenus || {
          create: function(){ return 'm1'; },
          update: function(id, p, cb){ if (cb) cb(); return Promise.resolve(); },
          remove: function(id, cb){ if (cb) cb(); return Promise.resolve(); },
          removeAll: function(cb){ if (cb) cb(); return Promise.resolve(); },
          onClicked: noopEvent()
        };

        window.chrome.webNavigation = window.chrome.webNavigation || {
          onBeforeNavigate: noopEvent(),
          onCommitted: noopEvent(),
          onCompleted: noopEvent(),
          onDOMContentLoaded: noopEvent(),
          getAllFrames: function(d, cb){ if (cb) cb([]); return Promise.resolve([]); }
        };

        window.chrome.webRequest = window.chrome.webRequest || {
          onBeforeRequest: noopEvent(),
          onBeforeSendHeaders: noopEvent(),
          onHeadersReceived: noopEvent(),
          onCompleted: noopEvent()
        };

        window.chrome.declarativeNetRequest = window.chrome.declarativeNetRequest || {
          updateDynamicRules: function(o, cb){ if (cb) cb(); return Promise.resolve(); },
          getDynamicRules: function(cb){ if (cb) cb([]); return Promise.resolve([]); }
        };

        window.chrome.i18n = window.chrome.i18n || { getMessage: function(k){ return k; } };
        if (typeof window.browser === 'undefined') {
          window.browser = window.chrome;
        }
      })();
    """.trimIndent()
  }
}
