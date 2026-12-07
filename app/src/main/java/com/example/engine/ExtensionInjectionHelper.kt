package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
  private val pageWebViewRefs = arrayOfNulls<WeakReference<WebView>>(4)
  private var activePopupRef: WeakReference<Pair<String, WebView>>? = null

  fun getBackgroundContainer(): FrameLayout = bgContainer

  fun registerPageWebView(slotIndex: Int, webView: WebView?) {
    if (slotIndex in pageWebViewRefs.indices) {
      pageWebViewRefs[slotIndex] = if (webView != null) WeakReference(webView) else null
    }
  }

  fun createPageBridge(): UserExtGlobalPageBridge = UserExtGlobalPageBridge()

  @SuppressLint("SetJavaScriptEnabled")
  fun syncBackgroundRunners() {
    val active = extensionRepo.extensions.value.filter { it.enabled && it.backgroundScripts.isNotEmpty() }
    val activeIds = active.map { it.id }.toSet()

    for (existingId in bgWebViews.keys.toList()) {
      if (existingId !in activeIds) {
        bgWebViews.remove(existingId)?.let { wv ->
          bgContainer.removeView(wv)
          runCatching {
            wv.stopLoading()
            wv.destroy()
          }
        }
      }
    }

    for (ext in active) {
      if (bgWebViews.containsKey(ext.id)) continue
      runCatching {
        val wv =
          WebView(context).apply {
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            setBackgroundColor(0x00000000)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
              runCatching {
                val workerProfile = ProfileStore.getInstance().getOrCreateProfile("meta_workers")
                WebViewCompat.setProfile(this, workerProfile.name)
              }
            }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            addJavascriptInterface(UserExtBridge(ext.id), "__UserExtBridge")
            webViewClient =
              object : WebViewClient() {
                override fun shouldInterceptRequest(
                  view: WebView,
                  request: WebResourceRequest,
                ): WebResourceResponse? {
                  return maybeInterceptExtensionResource(request)
                }
              }
          }
        bgWebViews[ext.id] = wv
        bgContainer.addView(wv, FrameLayout.LayoutParams(1, 1))
        val scriptsHtml =
          ext.backgroundScripts.joinToString("\n") { rel ->
            val js = extensionRepo.readExtensionFile(ext, rel).orEmpty()
            "<script>\n$js\n</script>"
          }
        val html =
          """
          <!DOCTYPE html><html><head><meta charset="utf-8"></head><body>
          <script>${buildExtensionShimJs(ext, isBackground = true, slotIndex = -1)}</script>
          $scriptsHtml
          </body></html>
          """.trimIndent()
        wv.loadDataWithBaseURL(
          "https://ext-${ext.id}.local/background.html",
          html,
          "text/html",
          "UTF-8",
          null,
        )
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
      )
    if (request.method.equals("OPTIONS", ignoreCase = true)) {
      return WebResourceResponse("text/plain", "utf-8", 204, "No Content", corsHeaders, ByteArrayInputStream(ByteArray(0)))
    }

    val extId = host.removePrefix("ext-").removeSuffix(".local")
    val ext = extensionRepo.extensions.value.firstOrNull { it.id == extId } ?: return null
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

      val sb = StringBuilder()
      sb.append("(function(){\n")
      sb.append(buildExtensionShimJs(ext, isBackground = false, slotIndex = slotIndex)).append("\n")
      for (cssRel in cssList) {
        val css = extensionRepo.readExtensionFile(ext, cssRel) ?: continue
        val b64 = Base64.encodeToString(css.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        sb.append(
          """
          try {
            var s = document.createElement('style');
            s.textContent = decodeURIComponent(escape(atob('$b64')));
            (document.head || document.documentElement).appendChild(s);
          } catch(e){}
          """.trimIndent()
        ).append("\n")
      }
      for (jsRel in jsList) {
        val js = extensionRepo.readExtensionFile(ext, jsRel) ?: continue
        val b64 = Base64.encodeToString(js.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        sb.append(
          """
          try {
            (0, eval)(decodeURIComponent(escape(atob('$b64'))));
          } catch(e){ console.warn('[Ext:${ext.name}]', e); }
          """.trimIndent()
        ).append("\n")
      }
      sb.append("})();")

      webView.evaluateJavascript(sb.toString(), null)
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
    val looksHtml =
      accept.contains("text/html", ignoreCase = true) ||
        lower.contains("recaptcha") ||
        lower.contains("hcaptcha") ||
        lower.contains("challenges.cloudflare")
    if (!looksHtml) return null

    val allFrameRules =
      extensionRepo.matchingRulesForUrl(url, runAtFilter = null, requireAllFrames = true)
    if (allFrameRules.isEmpty()) return null

    return runCatching {
      val reqBuilder = Request.Builder().url(url)
      for ((k, v) in request.requestHeaders) {
        if (
          !k.equals("Accept-Encoding", ignoreCase = true) &&
            !k.equals("Host", ignoreCase = true) &&
            !k.equals("Content-Length", ignoreCase = true) &&
            !k.equals("Connection", ignoreCase = true)
        ) {
          reqBuilder.header(k, v)
        }
      }
      val cookieHeader = cookieManager.getCookie(url)
      if (!cookieHeader.isNullOrBlank()) {
        reqBuilder.header("Cookie", cookieHeader)
      }
      NativeHttpClient.client.newCall(reqBuilder.build()).execute().use { resp ->
        for (sc in resp.headers("Set-Cookie")) {
          if (sc.isNotBlank()) cookieManager.setCookie(url, sc)
        }
        val contentType = resp.header("Content-Type").orEmpty()
        if (!resp.isSuccessful || !contentType.contains("text/html", ignoreCase = true)) {
          return@use null
        }
        val rawHtml = resp.body?.string() ?: return@use null
        // Strip meta CSP if present so extension captcha solver scripts can execute inside iframe
        val html = rawHtml.replace(Regex("<meta[^>]*http-equiv=[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE), "")

        val startPayload = StringBuilder()
        val idlePayload = StringBuilder()

        for ((ext, rules) in allFrameRules.groupBy { it.first }) {
          val startRules = rules.filter { it.second.runAt == "document_start" }
          val idleRules = rules.filter { it.second.runAt != "document_start" }

          if (startRules.isNotEmpty()) {
            startPayload.append(buildSubframeBlock(ext, startRules.flatMap { it.second.cssFiles }.distinct(), startRules.flatMap { it.second.jsFiles }.distinct(), slotIndex))
          }
          if (idleRules.isNotEmpty()) {
            idlePayload.append(buildSubframeBlock(ext, idleRules.flatMap { it.second.cssFiles }.distinct(), idleRules.flatMap { it.second.jsFiles }.distinct(), slotIndex))
          }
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
          modified =
            if (modified.contains("</body>", ignoreCase = true)) {
              modified.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), "$idlePayload</body>")
            } else {
              "$modified$idlePayload"
            }
        }

        WebResourceResponse(
          "text/html",
          "UTF-8",
          ByteArrayInputStream(modified.toByteArray(Charsets.UTF_8)),
        )
      }
    }.getOrNull()
  }

  private fun buildSubframeBlock(
    ext: InstalledExtension,
    cssFiles: List<String>,
    jsFiles: List<String>,
    slotIndex: Int,
  ): String = buildString {
    append("<script>")
    append(buildExtensionShimJs(ext, isBackground = false, slotIndex = slotIndex))
    for (cssRel in cssFiles) {
      val css = extensionRepo.readExtensionFile(ext, cssRel) ?: continue
      val b64 = Base64.encodeToString(css.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
      append("try{var st=document.createElement('style');st.textContent=decodeURIComponent(escape(atob('$b64')));(document.head||document.documentElement).appendChild(st);}catch(e){}")
    }
    for (jsRel in jsFiles) {
      val js = extensionRepo.readExtensionFile(ext, jsRel) ?: continue
      val b64 = Base64.encodeToString(js.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
      append("try{(0,eval)(decodeURIComponent(escape(atob('$b64'))));}catch(e){console.warn('[ExtFrame:${ext.name}]',e);}")
    }
    append("</script>")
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
      val rawHtml = extensionRepo.readExtensionFile(ext, popupRel).orEmpty()
        .replace(Regex("<meta[^>]*http-equiv=[\"']?Content-Security-Policy[\"']?[^>]*>", RegexOption.IGNORE_CASE), "")
      val shimTag = "<script>${buildExtensionShimJs(ext, isBackground = false, slotIndex = -1)}</script>"
      val headRegex = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
      val headMatch = headRegex.find(rawHtml)
      val patchedHtml =
        if (headMatch != null) {
          rawHtml.replaceRange(headMatch.range, "${headMatch.value}$shimTag")
        } else {
          "$shimTag$rawHtml"
        }
      val cleanRel = popupRel.trimStart('/')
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
      val changeEntry = JSONObject().apply {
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

  private fun dispatchMessageToBackground(extId: String, slotIndex: Int, reqId: String, msgJson: String) {
    val bgWv = bgWebViews[extId]
    if (bgWv == null) {
      resolvePageMessage(extId, slotIndex, reqId, "{}")
      return
    }
    bgWv.post {
      bgWv.evaluateJavascript(
        "window.__userExtDispatch && window.__userExtDispatch(${JSONObject.quote(reqId)}, $slotIndex, ${JSONObject.quote(msgJson)});",
        null,
      )
    }
  }

  private fun resolvePageMessage(extId: String, slotIndex: Int, reqId: String, replyJson: String) {
    if (slotIndex in pageWebViewRefs.indices) {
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
    }
  }

  /**
   * Bridge exposed to every Page WebView (and subframes) as `__UserExtGlobalBridge`.
   */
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
  }

  /**
   * Bridge exposed inside each extension's Background and Popup WebView as `__UserExtBridge`.
   */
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
    fun sendToBackground(reqId: String, msgJson: String) {
      dispatchMessageToBackground(extId, -1, reqId, msgJson)
    }

    @JavascriptInterface
    fun replyFromBackground(slotIndex: Int, reqId: String, replyJson: String) {
      resolvePageMessage(extId, slotIndex, reqId, replyJson)
    }

    @JavascriptInterface
    fun sendToTab(slotIndex: Int, msgJson: String) {
      val targetWv = pageWebViewRefs.getOrNull(slotIndex)?.get() ?: return
      val js = broadcastToFramesJs("contentMsg", extId, msgJson)
      targetWv.post { targetWv.evaluateJavascript(js, null) }
    }

    @JavascriptInterface
    fun nativeFetch(reqId: String, url: String, method: String, headersJson: String, body: String) {
      scope.launch {
        val targetWv = bgWebViews[extId]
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
        targetWv?.post {
          targetWv.evaluateJavascript(
            "window.__userExtResolve && window.__userExtResolve(${JSONObject.quote(reqId)}, ${JSONObject.quote(resultJson)});",
            null,
          )
        }
      }
    }
  }

  private fun parseVal(raw: String): Any {
    val t = raw.trim()
    return when {
      t == "true" -> true
      t == "false" -> false
      t.startsWith("{") -> JSONObject(t)
      t.startsWith("[") -> JSONArray(t)
      t.startsWith("\"") && t.endsWith("\"") -> JSONObject("{\"v\":$t}").getString("v")
      t.toLongOrNull() != null -> t.toLong()
      t.toDoubleOrNull() != null -> t.toDouble()
      else -> t
    }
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
        put("name", ext.name)
        put("version", ext.version)
        put("description", ext.description)
      }

    return """
      (function(){
        var EXT_ID = ${JSONObject.quote(extId)};
        var SLOT_IDX = $slotIndex;
        if (window['__userExtShim_' + EXT_ID]) return;
        window['__userExtShim_' + EXT_ID] = true;

        var B = window.__UserExtBridge;
        var G = window.__UserExtGlobalBridge;
        var listeners = [];
        var storageListeners = [];
        var pendingFetch = {};
        var pendingMsgs = {};
        var seq = 1;

        var prevResolvePage = window.__userExtResolvePageMsg;
        window.__userExtResolvePageMsg = function(targetExtId, reqId, replyJson) {
          if (targetExtId === EXT_ID && pendingMsgs[reqId]) {
            var cb = pendingMsgs[reqId];
            delete pendingMsgs[reqId];
            try { cb(replyJson ? JSON.parse(replyJson) : {}); } catch(e){ cb({}); }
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
              try { cb(d.b ? JSON.parse(d.b) : {}); } catch(e){ cb({}); }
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

        window.__userExtDispatch = function(reqId, fromSlot, msgJson) {
          var msg = JSON.parse(msgJson || "{}");
          var replied = false;
          var sendResponse = function(reply) {
            if (replied) return;
            replied = true;
            if (B && typeof B.replyFromBackground === 'function') {
              B.replyFromBackground(Number(fromSlot), String(reqId), JSON.stringify(reply === undefined ? {} : reply));
            }
          };
          var anyAsync = false;
          for (var i = 0; i < listeners.length; i++) {
            try {
              var r = listeners[i](msg, { id: EXT_ID, tab: { id: Number(fromSlot) + 1000 } }, sendResponse);
              if (r === true) anyAsync = true;
            } catch(e){}
          }
          if (!anyAsync && !replied) {
            sendResponse({});
          }
        };

        if (${if (isBackground) "true" else "false"} && B) {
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
              B.nativeFetch(id, u, (init && init.method) || 'GET', JSON.stringify((init && init.headers) || {}), (init && init.body) || '');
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

        window.chrome = window.chrome || {};
        window.chrome.runtime = window.chrome.runtime || {
          id: EXT_ID,
          lastError: null,
          getURL: function(p) { return 'https://ext-' + EXT_ID + '.local/' + String(p || '').replace(/^\/+/, ''); },
          getManifest: function() { return ${manifestObj.toString()}; },
          onMessage: { addListener: function(fn){ listeners.push(fn); }, removeListener: function(){} },
          onInstalled: { addListener: function(){}, removeListener: function(){} },
          sendMessage: function(msg, cb) {
            if (typeof msg === 'string' && arguments.length >= 2 && typeof arguments[1] !== 'function') {
              msg = arguments[1];
              cb = arguments[2];
            }
            var reqId = 'm_${safeSuffix}_' + (seq++);
            var p = new Promise(function(resolve) {
              var done = false;
              var finish = function(val) {
                if (done) return;
                done = true;
                resolve(val || {});
                if (typeof cb === 'function') {
                  try { cb(val || {}); } catch(e){}
                }
              };
              pendingMsgs[reqId] = finish;
              setTimeout(function(){
                if (pendingMsgs[reqId]) {
                  delete pendingMsgs[reqId];
                  finish({});
                }
              }, 8000);

              if (G && typeof G.sendToBackground === 'function') {
                G.sendToBackground(EXT_ID, SLOT_IDX, reqId, JSON.stringify(msg || {}));
              } else if (B && typeof B.sendToBackground === 'function') {
                B.sendToBackground(reqId, JSON.stringify(msg || {}));
              } else {
                finish({});
              }
            });
            return p;
          }
        };
        window.chrome.storage = window.chrome.storage || {
          local: storageArea,
          sync: storageArea,
          managed: storageArea,
          onChanged: {
            addListener: function(fn){ if (typeof fn === 'function') storageListeners.push(fn); },
            removeListener: function(){}
          }
        };
        window.chrome.tabs = window.chrome.tabs || {
          query: function(q, cb){
            var arr = [{ id: 1000, active: true, url: location.href }];
            if (typeof cb === 'function') cb(arr);
            return Promise.resolve(arr);
          },
          sendMessage: function(tabId, msg, cb){
            var sIdx = Number(tabId) >= 1000 ? (Number(tabId) - 1000) % 4 : 0;
            if (B && typeof B.sendToTab === 'function') B.sendToTab(sIdx, JSON.stringify(msg || {}));
            if (typeof cb === 'function') cb({});
            return Promise.resolve({});
          }
        };
        window.chrome.i18n = window.chrome.i18n || { getMessage: function(k){ return k; } };
        if (typeof window.browser === 'undefined') {
          window.browser = window.chrome;
        }
      })();
    """.trimIndent()
  }
}
