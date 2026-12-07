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
  private val pendingBgMessages = ConcurrentHashMap<String, (String) -> Unit>()

  fun getBackgroundContainer(): FrameLayout = bgContainer

  @SuppressLint("SetJavaScriptEnabled")
  fun syncBackgroundRunners() {
    val active = extensionRepo.extensions.value.filter { it.enabled && it.backgroundScripts.isNotEmpty() }
    val activeIds = active.map { it.id }.toSet()

    // Remove disabled/deleted background runners
    for (existingId in bgWebViews.keys.toList()) {
      if (existingId !in activeIds) {
        bgWebViews.remove(existingId)?.let { wv ->
          bgContainer.removeView(wv)
          wv.stopLoading()
          wv.destroy()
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
            webViewClient = WebViewClient()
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
          <script>${buildExtensionShimJs(ext.id, isBackground = true)}</script>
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

  fun injectMatchingScripts(webView: WebView, url: String, runAt: String) {
    val matches = extensionRepo.matchingRulesForUrl(url, runAtFilter = runAt)
    if (matches.isEmpty()) return

    val groupedByExt = matches.groupBy { it.first }
    for ((ext, rules) in groupedByExt) {
      val cssList = rules.flatMap { it.second.cssFiles }.distinct()
      val jsList = rules.flatMap { it.second.jsFiles }.distinct()
      if (cssList.isEmpty() && jsList.isEmpty()) continue

      val sb = StringBuilder()
      sb.append("(function(){\n")
      sb.append(buildExtensionShimJs(ext.id, isBackground = false)).append("\n")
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
  ): WebResourceResponse? {
    if (request.isForMainFrame) return null
    if (!request.method.equals("GET", ignoreCase = true)) return null
    val url = request.url?.toString().orEmpty()
    val accept = request.requestHeaders["Accept"] ?: request.requestHeaders["accept"] ?: ""
    if (!accept.contains("text/html", ignoreCase = true)) return null

    val allFrameRules =
      extensionRepo.matchingRulesForUrl(url, runAtFilter = null, requireAllFrames = true)
    if (allFrameRules.isEmpty()) return null

    return runCatching {
      val reqBuilder = Request.Builder().url(url)
      for ((k, v) in request.requestHeaders) {
        reqBuilder.header(k, v)
      }
      val cookieHeader = cookieManager.getCookie(url)
      if (!cookieHeader.isNullOrBlank()) {
        reqBuilder.header("Cookie", cookieHeader)
      }
      NativeHttpClient.client.newCall(reqBuilder.build()).execute().use { resp ->
        val contentType = resp.header("Content-Type").orEmpty()
        if (!resp.isSuccessful || !contentType.contains("text/html", ignoreCase = true)) {
          return@use null
        }
        val html = resp.body?.string() ?: return@use null
        val injectedPayload = buildString {
          for ((ext, rules) in allFrameRules.groupBy { it.first }) {
            append("<script>")
            append(buildExtensionShimJs(ext.id, isBackground = false))
            for (jsRel in rules.flatMap { it.second.jsFiles }.distinct()) {
              val js = extensionRepo.readExtensionFile(ext, jsRel) ?: continue
              val b64 = Base64.encodeToString(js.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
              append("try{(0,eval)(decodeURIComponent(escape(atob('$b64'))));}catch(e){}")
            }
            append("</script>")
          }
        }
        val modified =
          if (html.contains("</body>", ignoreCase = true)) {
            html.replaceFirst(Regex("</body>", RegexOption.IGNORE_CASE), "$injectedPayload</body>")
          } else {
            html + injectedPayload
          }
        WebResourceResponse(
          "text/html",
          "UTF-8",
          ByteArrayInputStream(modified.toByteArray(Charsets.UTF_8)),
        )
      }
    }.getOrNull()
  }

  fun createPopupWebView(ext: InstalledExtension): WebView {
    return WebView(context).apply {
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
          override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            view.evaluateJavascript(buildExtensionShimJs(ext.id, isBackground = false), null)
          }
        }
      val popupRel = ext.popupPath ?: "popup.html"
      val rawHtml = extensionRepo.readExtensionFile(ext, popupRel).orEmpty()
      val patchedHtml =
        if (rawHtml.contains("<head>", ignoreCase = true)) {
          rawHtml.replaceFirst(
            Regex("<head>", RegexOption.IGNORE_CASE),
            "<head><script>${buildExtensionShimJs(ext.id, isBackground = false)}</script>",
          )
        } else {
          "<script>${buildExtensionShimJs(ext.id, isBackground = false)}</script>$rawHtml"
        }
      val popupFile = File(ext.directoryPath, popupRel)
      val baseUrl = "file://${popupFile.parentFile?.absolutePath ?: ext.directoryPath}/"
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

  inner class UserExtBridge(private val extId: String) {
    @JavascriptInterface
    fun storageGet(keysJson: String): String {
      val map = getExtStore(extId)
      val out = JSONObject()
      val trimmed = keysJson.trim()
      if (trimmed == "null" || trimmed.isEmpty()) {
        for ((k, v) in map) out.put(k, parseVal(v))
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
        map[k]?.let { out.put(k, parseVal(it)) }
      }
      return out.toString()
    }

    @JavascriptInterface
    fun storageSet(objJson: String) {
      val map = getExtStore(extId)
      val obj = runCatching { JSONObject(objJson) }.getOrNull() ?: return
      val it = obj.keys()
      while (it.hasNext()) {
        val k = it.next()
        val v = obj.get(k)
        map[k] = if (v is String) JSONObject.quote(v) else v.toString()
      }
      persistExtStore(extId, map)
    }

    @JavascriptInterface
    fun readAssetText(relPath: String): String {
      val ext = extensionRepo.extensions.value.firstOrNull { it.id == extId } ?: return ""
      return extensionRepo.readExtensionFile(ext, relPath).orEmpty()
    }

    @JavascriptInterface
    fun sendToBackground(reqId: String, msgJson: String) {
      val bgWv = bgWebViews[extId]
      if (bgWv == null) {
        return
      }
      bgWv.post {
        bgWv.evaluateJavascript(
          "window.__userExtDispatch && window.__userExtDispatch(${JSONObject.quote(reqId)}, ${JSONObject.quote(msgJson)});",
          null,
        )
      }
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
            JSONObject()
              .apply {
                put("status", resp.status)
                put("statusText", resp.statusText)
                put("bodyText", resp.bodyText)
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
  }

  private fun buildExtensionShimJs(extId: String, isBackground: Boolean): String {
    return """
      (function(){
        if (window.__userExtShim_${extId.replace("-", "_")}) return;
        window.__userExtShim_${extId.replace("-", "_")} = true;
        var B = window.__UserExtBridge;
        var listeners = [];
        var pending = {};
        var seq = 1;
        window.__userExtResolve = function(id, json) {
          var cb = pending[id];
          if (!cb) return;
          delete pending[id];
          var d = JSON.parse(json);
          if (d.error) cb.reject(new Error(d.error));
          else cb.resolve(d);
        };
        window.__userExtDispatch = function(reqId, msgJson) {
          var msg = JSON.parse(msgJson || "{}");
          for (var i=0; i<listeners.length; i++) {
            try { listeners[i](msg, {}, function(){}); } catch(e){}
          }
        };
        if (${if (isBackground) "true" else "false"} && B) {
          var origFetch = window.fetch;
          window.fetch = function(url, init) {
            var u = typeof url === 'string' ? url : (url && url.url) || '';
            if (!u.startsWith('http')) return origFetch(url, init);
            return new Promise(function(res, rej) {
              var id = 'uf_' + (seq++);
              pending[id] = {
                resolve: function(r) {
                  res({
                    ok: r.status >= 200 && r.status < 300,
                    status: r.status,
                    text: function(){ return Promise.resolve(r.bodyText); },
                    json: function(){ return Promise.resolve(JSON.parse(r.bodyText)); }
                  });
                },
                reject: rej
              };
              B.nativeFetch(id, u, (init && init.method) || 'GET', JSON.stringify((init && init.headers) || {}), (init && init.body) || '');
            });
          };
        }
        window.chrome = window.chrome || {};
        window.chrome.runtime = window.chrome.runtime || {
          id: '$extId',
          getURL: function(p) { return 'https://ext-$extId.local/' + String(p || '').replace(/^\/+/, ''); },
          onMessage: { addListener: function(fn){ listeners.push(fn); }, removeListener: function(){} },
          sendMessage: function(msg, cb) {
            if (B) B.sendToBackground('bg_' + (seq++), JSON.stringify(msg || {}));
            if (typeof cb === 'function') setTimeout(function(){ cb({}); }, 0);
            return Promise.resolve({});
          }
        };
        window.chrome.storage = window.chrome.storage || {
          local: {
            get: function(keys, cb) {
              var r = {};
              try { r = JSON.parse(B ? B.storageGet(keys == null ? 'null' : JSON.stringify(typeof keys === 'string' ? [keys] : keys)) : '{}'); } catch(e){}
              if (typeof cb === 'function') cb(r);
              return Promise.resolve(r);
            },
            set: function(obj, cb) {
              try { if (B) B.storageSet(JSON.stringify(obj || {})); } catch(e){}
              if (typeof cb === 'function') cb();
              return Promise.resolve();
            }
          }
        };
        window.chrome.i18n = window.chrome.i18n || { getMessage: function(k){ return k; } };
      })();
    """.trimIndent()
  }
}
