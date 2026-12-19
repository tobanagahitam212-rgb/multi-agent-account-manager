package com.hendra.musemultiapp

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Host actions the broker needs from whichever UI surface is alive
 * (account activity and/or the extension panel). Implementations must
 * be safe to call from a WebView JS bridge thread: hop to the UI
 * thread internally where needed.
 */
interface ExtensionHostActions {
    /** JSON object for chrome.tabs.query/get (the open account tab). */
    fun tabInfoJson(): String
    fun evalInAccountPage(script: String, callback: (String?) -> Unit)
    fun openExternalUrl(url: String)
    fun openOptionsPage(extId: String)
    fun openExtensionPage(extId: String, path: String, isOptions: Boolean)
    fun closePopup()
    fun reportContentHeight(cssPx: Int)
    fun reloadPopup()
    fun showNotification(title: String, message: String)
}

/** Background declaration parsed from panel JSON, manifest as fallback. */
data class ExtensionBackgroundConfig(
    val scripts: List<String>,
    val page: String?,
    val type: String?,
    val persistent: Boolean,
) {
    val hasBackground: Boolean get() = scripts.isNotEmpty() || page != null
    fun signature(version: String): String =
        version + "|" + scripts.joinToString(",") + "|" +
            (page ?: "") + "|" + (type ?: "")

    companion object {
        fun from(ext: PanelExtension): ExtensionBackgroundConfig {
            var scripts = ext.backgroundScripts
            var page = ext.backgroundPage
            var type = ext.backgroundType
            var persistent = ext.backgroundPersistent
            if (scripts.isEmpty() && page == null) {
                try {
                    val manifest = JSONObject(ext.rawJson)
                        .optJSONObject("manifest")
                    val background = manifest?.optJSONObject("background")
                    if (background != null) {
                        val worker = background.optString("service_worker")
                        val scriptArray = background.optJSONArray("scripts")
                        scripts = when {
                            worker.isNotEmpty() -> listOf(worker)
                            scriptArray != null -> (0 until scriptArray.length())
                                .map { scriptArray.optString(it) }
                                .filter { it.isNotEmpty() }
                            else -> emptyList()
                        }
                        page = background.optString("page")
                            .takeIf { it.isNotEmpty() }
                        if (type.isNullOrEmpty()) {
                            type = background.optString("type")
                                .takeIf { it.isNotEmpty() }
                        }
                        persistent = background.optBoolean(
                            "persistent", persistent)
                    }
                } catch (_: Exception) {
                    // Raw JSON is best-effort; panel fields already parsed.
                }
            }
            return ExtensionBackgroundConfig(scripts, page, type, persistent)
        }
    }
}

/** Serves installed extension files from the fake extension host. */
object ExtensionFiles {
    const val HOST = "maam-extension.local"
    const val MAX_FILE_BYTES = 10L * 1024 * 1024

    fun notFound(): WebResourceResponse = WebResourceResponse(
        "text/plain", "utf-8", 404, "Not Found", emptyMap(),
        ByteArrayInputStream("Not found".toByteArray(Charsets.UTF_8)),
    )

    fun extensionDir(root: File, extId: String): File? = try {
        val dir = File(root, extId).canonicalFile
        val rootCanonical = root.canonicalFile
        if (dir.path.startsWith(rootCanonical.path + File.separator)) dir
        else null
    } catch (_: Exception) {
        null
    }

    fun fileInExtension(root: File, extId: String, relPath: String): File? {
        val dir = extensionDir(root, extId) ?: return null
        return try {
            val target = File(dir, relPath.trimStart('/')).canonicalFile
            if (target.path.startsWith(dir.path + File.separator) &&
                target.isFile && target.length() <= MAX_FILE_BYTES
            ) target else null
        } catch (_: Exception) {
            null
        }
    }

    fun readText(root: File, extId: String, relPath: String): String? =
        try {
            fileInExtension(root, extId, relPath)?.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }

    /**
     * Serve one fake-host URL for [ext]. Canonical URLs are
     * `/<extensionId>/<path>`; an absolute path inside the extension
     * (`/popup.js`) means its root in Chrome, so serve that too.
     * [htmlTransform] injects the context shim into HTML pages.
     */
    fun serve(
        root: File,
        ext: PanelExtension,
        url: Uri,
        htmlTransform: (String) -> String,
    ): WebResourceResponse {
        val segments = url.pathSegments ?: return notFound()
        if (segments.isEmpty()) return notFound()
        val relPath = if (segments[0] == ext.id) {
            segments.drop(1).joinToString("/")
        } else {
            segments.joinToString("/")
        }
        if (relPath.isEmpty()) return notFound()
        val target = fileInExtension(root, ext.id, relPath) ?: return notFound()
        val bytes = try {
            target.readBytes()
        } catch (_: Exception) {
            return notFound()
        }
        val mime = mimeForPath(relPath)
        if (mime == "text/html") {
            val html = htmlTransform(String(bytes, Charsets.UTF_8))
            return WebResourceResponse(
                mime, "utf-8", 200, "OK",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)),
            )
        }
        val encoding = if (mime.startsWith("text/") ||
            mime == "application/json" || mime == "application/javascript"
        ) "utf-8" else null
        return WebResourceResponse(
            mime, encoding, 200, "OK",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(bytes),
        )
    }

    fun mimeForPath(path: String): String =
        when (path.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "txt" -> "text/plain"
            "xml" -> "application/xml"
            "wasm" -> "application/wasm"
            "mp3" -> "audio/mpeg"
            "mp4" -> "video/mp4"
            else -> "application/octet-stream"
        }
}

/**
 * JavascriptInterface exposed as `__maamExtNative` in background,
 * popup, options, and account (content) WebViews. Popup/background/
 * options bridges are bound to one extension + context; the account
 * bridge is bound to the content context and the envelope names the
 * extension (the content runtime captures and deletes the bridge at
 * document start, and the broker still validates every envelope).
 */
class ExtensionNativeBridge internal constructor(
    internal val boundExtId: String?,
    internal val boundContext: String,
    webView: WebView,
    internal val actions: ExtensionHostActions?,
) {
    internal val webViewRef = WeakReference(webView)

    @JavascriptInterface
    fun post(envelopeJson: String): String =
        ExtensionRuntimeManager.handlePost(this, envelopeJson)
}

/**
 * App-process-level extension runtime: one hidden background WebView
 * per enabled extension with a background declaration, plus the
 * native broker every context (background/popup/options/content)
 * talks to through `__maamExtNative.post`.
 *
 * Backgrounds live as long as the app process: they survive popup
 * close and account-activity close (detached from the decor view,
 * never destroyed until the extension is disabled/deleted/restarted
 * or fails). Storage is one native store per extension under
 * `extensionsRoot/.maam-runtime/` shared by all contexts, with
 * onChanged broadcast. Popup/background fetch is proxied natively
 * (CORS bypass, credentials stripped, private targets refused).
 *
 * Envelope protocol (shared with the content runtime):
 * `{v:1, extId, context, instanceId, type, requestId?, payload}`.
 * Types: register, unregister, lifecycleReady, contextError,
 * storageGet/Set/Remove/Clear/Seed, sendMessage, messageResponse,
 * connect, portMessage, portDisconnect, fetch, scripting,
 * tabsQuery/Get/Create/Update/Reload, actionSet/Get,
 * alarmsCreate/Get/GetAll/Clear/ClearAll, openOptions, openExternal,
 * closePopup, reportContentHeight, reloadPopup, reloadExtension,
 * getContexts, notification.
 * Native delivery into a context:
 * `__maamExtDeliver(requestId,payloadJson)`,
 * `__maamExtMessage(channelId,envelopeJson)`,
 * `__maamExtPortOpen(portId,name,senderJson)`,
 * `__maamExtPortMessage(portId,messageJson)`,
 * `__maamExtPortDisconnect(portId,errorJson)`,
 * `__maamExtEvent(type,payloadJson)` with type storageChanged /
 * installed / startup / alarm / actionClicked.
 */
object ExtensionRuntimeManager {
    private const val BRIDGE_NAME = "__maamExtNative"
    private const val BACKGROUND_START_TIMEOUT_MS = 20_000L
    private const val BACKGROUND_RETRY_COOLDOWN_MS = 30_000L
    private const val MESSAGE_TIMEOUT_MS = 20_000L
    private const val WAKEUP_TIMEOUT_MS = 12_000L
    private const val FETCH_MAX_BYTES = 10 * 1024 * 1024
    private const val STORAGE_LOCAL_CAP = 10_485_760
    private const val STORAGE_SYNC_CAP = 102_400
    private const val STORAGE_SYNC_ITEM_CAP = 8_192
    private const val NO_RECEIVER =
        "Could not establish connection. Receiving end does not exist."
    private const val PORT_CLOSED =
        "The message port closed before a response was received."

    private val lock = Any()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val fetchExecutor = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "maam-ext-fetch").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var extensionsRoot: File? = null
    private var registry: Map<String, PanelExtension> = emptyMap()
    private var accountWebViewRef: WeakReference<WebView>? = null
    private var accountActions: ExtensionHostActions? = null
    private var lastPopupActions: ExtensionHostActions? = null

    /** Panel hooks; set on updateData, cleared on dismissAll. */
    @Volatile
    var onBackgroundFailure: ((extId: String, reason: String) -> Unit)? = null

    @Volatile
    var onActionChanged: ((extId: String) -> Unit)? = null

    private class ContextHandle(
        val extId: String,
        val context: String,
        var instanceId: String,
        val webViewRef: WeakReference<WebView>,
        var actions: ExtensionHostActions?,
        var onMessage: Boolean = false,
        var onConnect: Boolean = false,
        var onInstalled: Boolean = false,
        var onStartup: Boolean = false,
        var url: String = "",
    )

    private class BackgroundState(
        val extId: String,
        val signature: String,
        val webView: WebView,
        val startedAtMs: Long,
    ) {
        var ready: Boolean = false
        var failure: String? = null
        var lastJsError: String? = null
        var timeoutRunnable: Runnable? = null
    }

    private class ChannelState(
        val channelId: String,
        val extId: String,
        val sender: ContextHandle,
        val requestId: String,
        val target: String,
        val message: Any?,
        val senderJson: JSONObject,
    ) {
        val remaining = mutableSetOf<String>()
        val openHolders = mutableSetOf<String>()
        var delivered: Boolean = false
        var done: Boolean = false
        var timeoutRunnable: Runnable? = null
    }

    private class PortState(
        val portId: String,
        val extId: String,
        val aInstance: String,
        val bInstance: String,
    )

    private class PendingPort(
        val portId: String,
        val extId: String,
        val sender: ContextHandle,
        val name: String,
        val target: String,
        var timeoutRunnable: Runnable? = null,
    )

    private class AlarmState(
        val extId: String,
        val name: String,
        var scheduledTimeMs: Long,
        var periodMinutes: Double?,
        var runnable: Runnable? = null,
    )

    private val contexts = mutableListOf<ContextHandle>()
    private val backgrounds = mutableMapOf<String, BackgroundState>()
    private val backgroundFailures = mutableMapOf<String, String>()
    private val channels = mutableMapOf<String, ChannelState>()
    private val ports = mutableMapOf<String, PortState>()
    private val pendingPorts = mutableMapOf<String, PendingPort>()
    private val alarms = mutableMapOf<String, AlarmState>()
    private val alarmsLoadedFor = mutableSetOf<String>()
    private val startupFiredFor = mutableSetOf<String>()
    private val pendingInstalled = mutableMapOf<String, JSONObject>()
    private val pendingStartup = mutableSetOf<String>()
    // extId -> area -> values (local/sync loaded from disk, session memory)
    private val storageCache =
        mutableMapOf<String, MutableMap<String, JSONObject>>()
    // extId -> action state object (badgeText/title/...), persisted in meta
    private val actionCache = mutableMapOf<String, JSONObject>()
    private val metaCache = mutableMapOf<String, JSONObject>()

    // ---- Registry / background lifecycle ----------------------------------

    /**
     * Sync the runtime with the latest panel data. Starts backgrounds
     * for enabled extensions, stops backgrounds (and drops contexts)
     * for disabled/deleted ones, attaches hidden background views to
     * [activity]'s decor when available.
     */
    fun updateExtensions(
        activity: Activity?,
        rootPath: String?,
        extensions: List<PanelExtension>,
    ) {
        val toStart = mutableListOf<PanelExtension>()
        synchronized(lock) {
            if (activity != null) appContext = activity.applicationContext
            if (!rootPath.isNullOrEmpty()) {
                val root = File(rootPath)
                if (extensionsRoot?.path != root.path) {
                    extensionsRoot = root
                    storageCache.clear()
                    metaCache.clear()
                    actionCache.clear()
                    alarmsLoadedFor.clear()
                }
            }
            registry = extensions.associateBy { it.id }
            val enabledIds = extensions.filter { it.enabled }
                .map { it.id }.toSet()
            for (extId in backgrounds.keys.toList()) {
                if (extId !in enabledIds) stopBackgroundLocked(extId)
            }
            for (ext in extensions) {
                if (!ext.enabled) {
                    dropContextsForExtensionLocked(ext.id)
                    backgroundFailures.remove(ext.id)
                } else if (ExtensionBackgroundConfig.from(ext).hasBackground) {
                    toStart.add(ext)
                }
                if (ext.enabled) loadAlarmsLocked(ext.id)
            }
        }
        for (ext in toStart) ensureBackground(activity, ext, force = false)
        if (activity != null) attachBackgrounds(activity)
    }

    /** Immediate toggle handling; the Rust round-trip re-syncs after. */
    fun onExtensionToggled(
        activity: Activity?,
        rootPath: String?,
        ext: PanelExtension,
        enabled: Boolean,
    ) {
        synchronized(lock) {
            if (activity != null) appContext = activity.applicationContext
            if (!rootPath.isNullOrEmpty() && extensionsRoot == null) {
                extensionsRoot = File(rootPath)
            }
            val updated = registry.toMutableMap()
            updated[ext.id] = ext
            registry = updated
            if (!enabled) {
                stopBackgroundLocked(ext.id)
                dropContextsForExtensionLocked(ext.id)
                backgroundFailures.remove(ext.id)
                cancelAlarmsLocked(ext.id, persist = false)
            } else {
                loadAlarmsLocked(ext.id)
            }
        }
        if (enabled) ensureBackground(activity, ext, force = true)
    }

    fun ensureBackground(
        activity: Activity?,
        ext: PanelExtension,
        force: Boolean,
    ) {
        val config = ExtensionBackgroundConfig.from(ext)
        if (!ext.enabled || !config.hasBackground) return
        val signature = config.signature(ext.version)
        synchronized(lock) {
            if (activity != null) appContext = activity.applicationContext
            val existing = backgrounds[ext.id]
            if (existing != null && existing.signature == signature &&
                existing.failure == null
            ) {
                if (activity != null) attachBackgroundsLocked(activity)
                return
            }
            if (existing != null && existing.failure != null && !force &&
                System.currentTimeMillis() - existing.startedAtMs <
                BACKGROUND_RETRY_COOLDOWN_MS
            ) {
                return
            }
            if (existing != null) stopBackgroundLocked(ext.id)
            if (extensionsRoot == null || appContext == null) {
                backgroundFailures[ext.id] =
                    "Extension folder unknown; close and reopen this account."
                return
            }
        }
        uiHandler.post { startBackground(ext, config, signature, activity) }
    }

    fun restartBackground(activity: Activity?, ext: PanelExtension) {
        synchronized(lock) { stopBackgroundLocked(ext.id) }
        ensureBackground(activity, ext, force = true)
    }

    fun backgroundFailure(extId: String): String? = synchronized(lock) {
        backgrounds[extId]?.failure ?: backgroundFailures[extId]
    }

    fun backgroundReady(extId: String): Boolean = synchronized(lock) {
        backgrounds[extId]?.ready == true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startBackground(
        ext: PanelExtension,
        config: ExtensionBackgroundConfig,
        signature: String,
        activity: Activity?,
    ) {
        val context = synchronized(lock) { appContext } ?: return
        val root = synchronized(lock) { extensionsRoot } ?: return
        // Re-check under lock: a toggle-off may have raced the post.
        synchronized(lock) {
            val current = registry[ext.id]
            if (current == null || !current.enabled) return
            if (backgrounds[ext.id]?.signature == signature &&
                backgrounds[ext.id]?.failure == null
            ) return
        }
        val webView = try {
            WebView(MutableContextWrapper(context))
        } catch (t: Throwable) {
            recordBackgroundFailure(
                ext.id, "Could not create background WebView: ${t.message}")
            return
        }
        val state = BackgroundState(
            ext.id, signature, webView, System.currentTimeMillis())
        synchronized(lock) {
            backgrounds[ext.id] = state
            backgroundFailures.remove(ext.id)
        }
        webView.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mediaPlaybackRequiresUserGesture = false
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            alpha = 0f
            addJavascriptInterface(
                ExtensionNativeBridge(ext.id, "background", this, null),
                BRIDGE_NAME,
            )
            webViewClient = BackgroundClient(ext, root, state)
            webChromeClient = BackgroundChromeClient(state)
        }
        try {
            webView.setRendererPriorityPolicy(
                WebView.RENDERER_PRIORITY_IMPORTANT, false)
        } catch (_: Throwable) {
            // API 26+; minSdk is 26 (GeckoView 162 floor).
        }
        if (activity != null) attachBackgrounds(activity)
        val timeout = Runnable {
            val failure: String
            synchronized(lock) {
                if (backgrounds[ext.id] !== state || state.ready) {
                    return@Runnable
                }
                failure = state.lastJsError?.let {
                    "Background script error: $it"
                } ?: "Background did not finish starting within " +
                    "${BACKGROUND_START_TIMEOUT_MS / 1000} seconds."
                state.failure = failure
                backgroundFailures[ext.id] = failure
            }
            onBackgroundFailure?.invoke(ext.id, failure)
        }
        state.timeoutRunnable = timeout
        uiHandler.postDelayed(timeout, BACKGROUND_START_TIMEOUT_MS)
        val page = config.page
        val url = if (page != null) {
            "https://${ExtensionFiles.HOST}/${ext.id}/" +
                page.trimStart('/').split('/')
                    .joinToString("/") { Uri.encode(it) }
        } else {
            val firstScript = config.scripts.firstOrNull().orEmpty()
            val dir = firstScript.substringBeforeLast('/', "")
            val prefix = if (dir.isEmpty()) "" else
                dir.split('/').joinToString("/") { Uri.encode(it) } + "/"
            "https://${ExtensionFiles.HOST}/${ext.id}/" +
                prefix + "__maam_background__.html"
        }
        webView.loadUrl(url)
        webView.onResume()
    }

    private fun syntheticBackgroundHtml(
        ext: PanelExtension,
        config: ExtensionBackgroundConfig,
    ): String {
        val isModule = config.type.equals("module", ignoreCase = true)
        val builder = StringBuilder()
        builder.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        builder.append("<title>").append(ext.name).append(" background</title>")
        builder.append("<script>")
            .append(ExtensionShim.build(ext, "background"))
            .append("</script></head><body>")
        for (script in config.scripts) {
            val src = "https://${ExtensionFiles.HOST}/${ext.id}/" +
                script.trimStart('/').split('/')
                    .joinToString("/") { Uri.encode(it) }
            if (isModule) {
                builder.append("<script type=\"module\" src=\"")
                    .append(src).append("\"></script>")
            } else {
                builder.append("<script src=\"").append(src)
                    .append("\"></script>")
            }
        }
        builder.append("</body></html>")
        return builder.toString()
    }

    private class BackgroundClient(
        private val ext: PanelExtension,
        private val root: File,
        private val state: BackgroundState,
    ) : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val url = request.url ?: return true
            if (url.host == ExtensionFiles.HOST) return false
            // A background page must never navigate away; external
            // links go to the account browser like tabs.create.
            val scheme = url.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                synchronized(lock) { accountActions }
                    ?.openExternalUrl(url.toString())
            }
            return true
        }

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? {
            val url = request.url ?: return null
            if (url.host != ExtensionFiles.HOST) return null
            val segments = url.pathSegments ?: return ExtensionFiles.notFound()
            if (segments.lastOrNull() == "__maam_background__.html") {
                val current = synchronized(lock) { registry[ext.id] } ?: ext
                val config = ExtensionBackgroundConfig.from(current)
                val html = syntheticBackgroundHtml(current, config)
                return WebResourceResponse(
                    "text/html", "utf-8", 200, "OK",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)),
                )
            }
            return ExtensionFiles.serve(root, ext, url) { html ->
                ExtensionShim.injectBackgroundHtml(html, ext)
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (request.isForMainFrame) {
                recordBackgroundFailure(
                    ext.id,
                    "Background page failed to load (${error.description}).",
                    state,
                )
            }
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail?,
        ): Boolean {
            recordBackgroundFailure(
                ext.id, "Background renderer process exited.", state)
            synchronized(lock) {
                if (backgrounds[ext.id] === state) {
                    backgrounds.remove(ext.id)
                }
                dropContextsForWebViewLocked(view)
            }
            uiHandler.post { runCatching { view.destroy() } }
            return true
        }
    }

    private class BackgroundChromeClient(
        private val state: BackgroundState,
    ) : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                synchronized(lock) {
                    if (state.lastJsError == null) {
                        state.lastJsError = message.message()
                            .take(300)
                    }
                }
            }
            return true
        }

        override fun onJsAlert(
            view: WebView,
            url: String?,
            message: String?,
            result: android.webkit.JsResult,
        ): Boolean {
            result.confirm()
            return true
        }

        override fun onJsConfirm(
            view: WebView,
            url: String?,
            message: String?,
            result: android.webkit.JsResult,
        ): Boolean {
            result.cancel()
            return true
        }

        override fun onJsPrompt(
            view: WebView,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: android.webkit.JsPromptResult,
        ): Boolean {
            result.cancel()
            return true
        }
    }

    private fun recordBackgroundFailure(
        extId: String,
        reason: String,
        state: BackgroundState? = null,
    ) {
        synchronized(lock) {
            val current = state ?: backgrounds[extId]
            if (current != null && !current.ready) {
                current.failure = reason
                current.timeoutRunnable?.let {
                    uiHandler.removeCallbacks(it)
                }
            }
            backgroundFailures[extId] = reason
        }
        onBackgroundFailure?.invoke(extId, reason)
    }

    /** Attach hidden 1x1 background views to the activity decor. */
    fun attachBackgrounds(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        uiHandler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            synchronized(lock) { attachBackgroundsLocked(activity) }
        }
    }

    private fun attachBackgroundsLocked(activity: Activity) {
        val decor = try {
            activity.window?.decorView as? ViewGroup
        } catch (_: Throwable) {
            null
        } ?: return
        for (state in backgrounds.values) {
            val webView = state.webView
            (webView.context as? MutableContextWrapper)?.baseContext =
                activity
            val parent = webView.parent as? ViewGroup
            if (parent === decor) continue
            parent?.removeView(webView)
            try {
                decor.addView(
                    webView,
                    FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM),
                )
                webView.visibility = View.VISIBLE
                webView.alpha = 0f
                webView.onResume()
            } catch (_: Throwable) {
                // Decor gone; background keeps running unattached.
            }
        }
    }

    /**
     * Detach background views from a closing activity without killing
     * them: backgrounds live while the app process lives.
     */
    fun detachBackgrounds(activity: Activity) {
        uiHandler.post {
            synchronized(lock) {
                val decor = try {
                    activity.window?.decorView as? ViewGroup
                } catch (_: Throwable) {
                    null
                }
                for (state in backgrounds.values) {
                    val webView = state.webView
                    if (decor != null && webView.parent === decor) {
                        decor.removeView(webView)
                    }
                    (webView.context as? MutableContextWrapper)
                        ?.baseContext = appContext
                }
            }
        }
    }

    private fun stopBackgroundLocked(extId: String) {
        val state = backgrounds.remove(extId) ?: return
        state.timeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingInstalled.remove(extId)
        pendingStartup.remove(extId)
        dropContextsForWebViewLocked(state.webView)
        uiHandler.post {
            try {
                (state.webView.parent as? ViewGroup)
                    ?.removeView(state.webView)
                state.webView.stopLoading()
                state.webView.removeJavascriptInterface(BRIDGE_NAME)
                state.webView.destroy()
            } catch (_: Throwable) {
                // Already destroyed.
            }
        }
    }

    // ---- Context registration (panel / account activity) ------------------

    /** Bridge for the account WebView (content context, many extensions). */
    fun contentBridge(
        webView: WebView,
        actions: ExtensionHostActions,
    ): ExtensionNativeBridge =
        ExtensionNativeBridge(null, "content", webView, actions)

    fun registerAccount(webView: WebView, actions: ExtensionHostActions) {
        synchronized(lock) {
            accountWebViewRef = WeakReference(webView)
            accountActions = actions
        }
    }

    /** Add the native bridge to a popup/options WebView. */
    fun registerPageContext(
        webView: WebView,
        ext: PanelExtension,
        context: String,
        actions: ExtensionHostActions,
    ) {
        synchronized(lock) { lastPopupActions = actions }
        webView.addJavascriptInterface(
            ExtensionNativeBridge(ext.id, context, webView, actions),
            BRIDGE_NAME,
        )
    }

    /**
     * A WebView went away (popup closed, account released): drop its
     * contexts, disconnect its ports, fail channels waiting on it.
     * Backgrounds are untouched unless the view is a background.
     */
    fun unregisterWebView(webView: WebView) {
        synchronized(lock) {
            if (accountWebViewRef?.get() === webView) {
                accountWebViewRef = null
                accountActions = null
            }
            dropContextsForWebViewLocked(webView)
        }
    }

    private fun dropContextsForExtensionLocked(extId: String) {
        val dropped = contexts.filter { it.extId == extId }
        if (dropped.isEmpty()) return
        contexts.removeAll(dropped)
        for (handle in dropped) onContextDroppedLocked(handle)
    }

    private fun dropContextsForWebViewLocked(webView: WebView) {
        val dropped = contexts.filter { it.webViewRef.get() === webView }
        if (dropped.isEmpty()) return
        contexts.removeAll(dropped)
        for (handle in dropped) onContextDroppedLocked(handle)
    }

    private fun onContextDroppedLocked(handle: ContextHandle) {
        // Disconnect ports involving this context; notify the other end.
        for (port in ports.values.toList()) {
            if (port.aInstance == handle.instanceId ||
                port.bInstance == handle.instanceId
            ) {
                ports.remove(port.portId)
                val otherInstance = if (port.aInstance == handle.instanceId) {
                    port.bInstance
                } else {
                    port.aInstance
                }
                findContextLocked(otherInstance)?.let { other ->
                    deliverPortDisconnect(other, port.portId, null)
                }
            }
        }
        for (pending in pendingPorts.values.toList()) {
            if (pending.sender.instanceId == handle.instanceId) {
                pendingPorts.remove(pending.portId)
                pending.timeoutRunnable?.let {
                    uiHandler.removeCallbacks(it)
                }
            }
        }
        // Channels this context was supposed to answer: count it out.
        for (channel in channels.values.toList()) {
            if (channel.sender.instanceId == handle.instanceId) {
                finishChannelLocked(channel, null)
            } else if (channel.remaining.remove(handle.instanceId) ||
                channel.openHolders.remove(handle.instanceId)
            ) {
                maybeFinishChannelWithoutResponseLocked(channel)
            }
        }
    }

    private fun findContextLocked(instanceId: String): ContextHandle? =
        contexts.firstOrNull { it.instanceId == instanceId }

    private fun liveContextsLocked(extId: String): List<ContextHandle> {
        val dead = contexts.filter { it.webViewRef.get() == null }
        if (dead.isNotEmpty()) {
            contexts.removeAll(dead)
            for (handle in dead) onContextDroppedLocked(handle)
        }
        return contexts.filter { it.extId == extId }
    }

    // ---- Delivery into contexts --------------------------------------------

    private fun evalInContext(handle: ContextHandle, script: String) {
        val webView = handle.webViewRef.get() ?: return
        uiHandler.post {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Throwable) {
                // View destroyed between check and post.
            }
        }
    }

    private fun deliverResult(
        handle: ContextHandle,
        requestId: String,
        payload: JSONObject,
    ) {
        evalInContext(
            handle,
            "window.__maamExtDeliver && window.__maamExtDeliver(" +
                "${JSONObject.quote(requestId)}, " +
                "${JSONObject.quote(payload.toString())})",
        )
    }

    private fun deliverEvent(
        handle: ContextHandle,
        type: String,
        payload: JSONObject,
    ) {
        evalInContext(
            handle,
            "window.__maamExtEvent && window.__maamExtEvent(" +
                "${JSONObject.quote(type)}, " +
                "${JSONObject.quote(payload.toString())})",
        )
    }

    private fun deliverPortDisconnect(
        handle: ContextHandle,
        portId: String,
        errorMessage: String?,
    ) {
        val errorJson = if (errorMessage == null) "null" else
            JSONObject().put("message", errorMessage).toString()
        evalInContext(
            handle,
            "window.__maamExtPortDisconnect && " +
                "window.__maamExtPortDisconnect(" +
                "${JSONObject.quote(portId)}, " +
                "${JSONObject.quote(errorJson)})",
        )
    }

    private fun okResponse(result: Any? = null): String =
        JSONObject().apply {
            put("ok", true)
            if (result != null) put("result", result)
        }.toString()

    private fun pendingResponse(): String =
        JSONObject().put("ok", true).put("pending", true).toString()

    private fun errorResponse(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()


    private fun jsonValueToString(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    private fun cloneJson(value: Any?): Any? = when (value) {
        is JSONObject -> try {
            JSONObject(value.toString())
        } catch (_: Exception) {
            JSONObject()
        }
        is JSONArray -> try {
            JSONArray(value.toString())
        } catch (_: Exception) {
            JSONArray()
        }
        else -> value
    }

    // ---- Envelope dispatch ---------------------------------------------------

    fun handlePost(bridge: ExtensionNativeBridge, envelopeJson: String): String {
        val envelope = try {
            JSONObject(envelopeJson)
        } catch (_: Exception) {
            return errorResponse("Invalid extension envelope")
        }
        if (envelope.optInt("v", 0) != 1) {
            return errorResponse("Unsupported extension envelope version")
        }
        val extId = envelope.optString("extId")
        val context = envelope.optString("context")
        val type = envelope.optString("type")
        val requestId = envelope.optString("requestId")
            .takeIf { it.isNotEmpty() && it != "null" }
        val payload = envelope.optJSONObject("payload") ?: JSONObject()
        val instanceId = envelope.optString("instanceId")
            .ifEmpty { payload.optString("instanceId") }
        if (extId.isEmpty() || context.isEmpty() || type.isEmpty()) {
            return errorResponse("Malformed extension envelope")
        }
        if (bridge.boundExtId != null && bridge.boundExtId != extId) {
            return errorResponse("Extension bridge bound to another extension")
        }
        if (bridge.boundContext != context) {
            return errorResponse("Extension context mismatch")
        }
        val ext = synchronized(lock) { registry[extId] }
            ?: return errorResponse("Unknown extension: $extId")
        if (!ext.enabled) {
            return errorResponse("Extension is disabled")
        }
        val sender = synchronized(lock) {
            resolveSenderLocked(bridge, extId, context, instanceId, payload)
        } ?: return errorResponse("Extension context is gone")
        return try {
            when (type) {
                "register" -> handleRegister(sender, payload)
                "unregister" -> {
                    synchronized(lock) {
                        if (sender.instanceId == instanceId) {
                            contexts.remove(sender)
                            onContextDroppedLocked(sender)
                        }
                    }
                    okResponse()
                }
                "lifecycleReady" -> handleLifecycleReady(sender, payload)
                "contextError" -> {
                    synchronized(lock) {
                        val state = backgrounds[extId]
                        if (context == "background" && state != null &&
                            state.lastJsError == null
                        ) {
                            state.lastJsError = payload.optString("message")
                                .take(300)
                        }
                    }
                    okResponse()
                }
                "storageGet" -> handleStorageGet(extId, payload)
                "storageSet" -> handleStorageSet(extId, payload, seed = false)
                "storageSeed" -> handleStorageSet(extId, payload, seed = true)
                "storageRemove" -> handleStorageRemove(extId, payload)
                "storageClear" -> handleStorageClear(extId, payload)
                "sendMessage" -> handleSendMessage(
                    sender, ext, requestId, payload)
                "messageResponse" ->
                    handleMessageResponse(sender, payload, requestId)
                "connect" -> handleConnect(sender, ext, payload)
                "portMessage" -> handlePortMessage(sender, payload)
                "portDisconnect" -> handlePortDisconnect(sender, payload)
                "fetch" -> handleFetch(sender, requestId, payload)
                "scripting" -> handleScripting(sender, ext, requestId, payload)
                "tabsQuery" -> handleTabsQuery(payload)
                "tabsGet" -> handleTabsGet(payload)
                "tabsCreate" -> handleTabsCreate(sender, ext, payload)
                "tabsUpdate" -> handleTabsUpdate(sender, ext, payload)
                "tabsReload" -> handleTabsReload()
                "actionSet" -> handleActionSet(extId, payload)
                "actionGet" -> handleActionGet(ext, payload)
                "alarmsCreate" -> handleAlarmsCreate(extId, payload)
                "alarmsGet" -> handleAlarmsGet(extId, payload)
                "alarmsGetAll" -> handleAlarmsGetAll(extId)
                "alarmsClear" -> handleAlarmsClear(extId, payload)
                "alarmsClearAll" -> handleAlarmsClearAll(extId)
                "openOptions", "openOptionsPage" ->
                    handleOpenOptions(sender, ext)
                "storageSetAccessLevel" -> okResponse()
                "tabsRemove" -> errorResponse(
                    "chrome.tabs.remove is not supported in Multi Muse " +
                        "(the account tab stays open)")
                "openExternal" -> handleOpenExternal(sender, payload)
                "closePopup" -> {
                    actionsFor(sender)?.let {
                        uiHandler.post { it.closePopup() }
                    }
                    okResponse()
                }
                "reportContentHeight" -> {
                    if (context == "popup") {
                        actionsFor(sender)?.reportContentHeight(
                            payload.optInt("cssPx", 0))
                    }
                    okResponse()
                }
                "reloadPopup" -> {
                    actionsFor(sender)?.let {
                        uiHandler.post { it.reloadPopup() }
                    }
                    okResponse()
                }
                "reloadExtension" -> {
                    restartBackground(null, ext)
                    okResponse()
                }
                "getContexts" -> handleGetContexts(extId)
                "notification" -> handleNotification(ext, payload)
                else -> errorResponse("Unsupported operation: $type")
            }
        } catch (t: Throwable) {
            errorResponse(t.message ?: "Extension runtime error")
        }
    }

    private fun resolveSenderLocked(
        bridge: ExtensionNativeBridge,
        extId: String,
        context: String,
        instanceId: String,
        payload: JSONObject,
    ): ContextHandle? {
        val webView = bridge.webViewRef.get() ?: return null
        if (instanceId.isNotEmpty()) {
            findContextLocked(instanceId)?.let { existing ->
                if (existing.extId == extId && existing.context == context) {
                    if (bridge.actions != null) {
                        existing.actions = bridge.actions
                    }
                    return existing
                }
            }
        }
        // Tolerate a context that posts before its register lands.
        val handle = ContextHandle(
            extId = extId,
            context = context,
            instanceId = instanceId.ifEmpty {
                context + "-" + System.identityHashCode(webView) +
                    "-" + extId
            },
            webViewRef = WeakReference(webView),
            actions = bridge.actions,
            url = payload.optString("url"),
        )
        replaceStaleContextsLocked(handle, webView)
        contexts.add(handle)
        return handle
    }

    private fun replaceStaleContextsLocked(
        handle: ContextHandle,
        webView: WebView,
    ) {
        val stale = contexts.filter { other ->
            other !== handle && other.extId == handle.extId &&
                other.context == handle.context &&
                (other.webViewRef.get() === webView ||
                    handle.context != "content")
        }
        if (stale.isNotEmpty()) {
            contexts.removeAll(stale)
            for (other in stale) onContextDroppedLocked(other)
        }
    }

    /** Listener flags arrive as booleans (popup/background) or counts (content). */
    private fun flagValue(payload: JSONObject, key: String): Boolean {
        val value = payload.opt(key)
        return when (value) {
            is Boolean -> value
            is Number -> value.toInt() > 0
            is String -> value == "true" || (value.toIntOrNull() ?: 0) > 0
            else -> false
        }
    }

    private fun handleRegister(
        sender: ContextHandle,
        payload: JSONObject,
    ): String {
        synchronized(lock) {
            sender.onMessage = flagValue(payload, "onMessage")
            sender.onConnect = flagValue(payload, "onConnect")
            sender.onInstalled = flagValue(payload, "onInstalled")
            sender.onStartup = flagValue(payload, "onStartup")
            val url = payload.optString("url")
            if (url.isNotEmpty()) sender.url = url
            flushQueuedLocked(sender.extId)
            deliverPendingLifecycleLocked(sender)
        }
        return okResponse(
            JSONObject()
                .put("registered", true)
                .put("backgroundReady", backgroundReady(sender.extId))
                .put("backgroundFailure",
                    backgroundFailure(sender.extId) ?: JSONObject.NULL),
        )
    }

    private fun handleLifecycleReady(
        sender: ContextHandle,
        payload: JSONObject,
    ): String {
        var failureToReport: Pair<String, String>? = null
        synchronized(lock) {
            if (payload.has("onMessage")) {
                sender.onMessage = flagValue(payload, "onMessage")
            }
            if (payload.has("onConnect")) {
                sender.onConnect = flagValue(payload, "onConnect")
            }
            if (payload.has("onInstalled")) {
                sender.onInstalled = flagValue(payload, "onInstalled")
            }
            if (payload.has("onStartup")) {
                sender.onStartup = flagValue(payload, "onStartup")
            }
            if (sender.context == "background") {
                val state = backgrounds[sender.extId]
                if (state != null && !state.ready) {
                    state.ready = true
                    state.failure = null
                    backgroundFailures.remove(sender.extId)
                    state.timeoutRunnable?.let {
                        uiHandler.removeCallbacks(it)
                    }
                    prepareLifecycleEventsLocked(sender.extId)
                }
            }
            flushQueuedLocked(sender.extId)
            deliverPendingLifecycleLocked(sender)
        }
        failureToReport?.let { (id, reason) ->
            onBackgroundFailure?.invoke(id, reason)
        }
        return okResponse()
    }

    /**
     * onInstalled (install/update by stored version) + onStartup
     * (once per process), queued until a background context with the
     * listener registered is present.
     */
    private fun prepareLifecycleEventsLocked(extId: String) {
        val ext = registry[extId] ?: return
        val meta = loadMetaLocked(extId)
        val previousVersion = meta.optString("version")
        if (previousVersion != ext.version) {
            val details = JSONObject().put(
                "reason",
                if (previousVersion.isEmpty()) "install" else "update",
            )
            if (previousVersion.isNotEmpty()) {
                details.put("previousVersion", previousVersion)
            }
            pendingInstalled[extId] = details
            meta.put("version", ext.version)
            saveMetaLocked(extId)
        }
        if (startupFiredFor.add(extId)) {
            pendingStartup.add(extId)
        }
    }

    private fun deliverPendingLifecycleLocked(sender: ContextHandle) {
        if (sender.context != "background") return
        val installed = pendingInstalled[sender.extId]
        if (installed != null && sender.onInstalled) {
            pendingInstalled.remove(sender.extId)
            deliverEvent(sender, "installed", installed)
        }
        if (pendingStartup.contains(sender.extId) && sender.onStartup) {
            pendingStartup.remove(sender.extId)
            deliverEvent(sender, "startup", JSONObject())
        }
    }

    private fun handleGetContexts(extId: String): String {
        val result = JSONArray()
        synchronized(lock) {
            for (handle in liveContextsLocked(extId)) {
                result.put(
                    JSONObject()
                        .put("contextType", when (handle.context) {
                            "background" -> "BACKGROUND"
                            "popup" -> "POPUP"
                            else -> "TAB"
                        })
                        .put("documentId", handle.instanceId)
                        .put("documentUrl", handle.url)
                        .put("frameId", 0)
                        .put("tabId", if (handle.context == "content") 1 else -1)
                        .put("windowId", 1)
                        .put("incognito", false),
                )
            }
        }
        return okResponse(result)
    }

    private fun handleNotification(
        ext: PanelExtension,
        payload: JSONObject,
    ): String {
        val title = payload.optString("title").ifEmpty { ext.name }
        val message = payload.optString("message")
        val id = payload.optString("id").ifEmpty { "maam-notification" }
        val context = synchronized(lock) { appContext }
        val actions = synchronized(lock) { accountActions ?: lastPopupActions }
        uiHandler.post {
            if (actions != null) {
                actions.showNotification(title, message)
            } else if (context != null) {
                Toast.makeText(
                    context,
                    if (message.isEmpty()) title else "$title\n$message",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        return okResponse(id)
    }

    private fun actionsFor(sender: ContextHandle): ExtensionHostActions? =
        sender.actions ?: synchronized(lock) {
            accountActions ?: lastPopupActions
        }

    private fun handleOpenOptions(
        sender: ContextHandle,
        ext: PanelExtension,
    ): String {
        if (ext.optionsPath == null) {
            return errorResponse("Extension has no options page")
        }
        val actions = actionsFor(sender)
            ?: return errorResponse(
                "No account browser is open to show the options page")
        uiHandler.post { actions.openOptionsPage(ext.id) }
        return okResponse()
    }

    private fun handleOpenExternal(
        sender: ContextHandle,
        payload: JSONObject,
    ): String {
        val url = payload.optString("url")
        val scheme = try {
            Uri.parse(url).scheme?.lowercase()
        } catch (_: Exception) {
            null
        }
        if (scheme !in listOf("http", "https", "mailto", "tel")) {
            return errorResponse("Unsupported URL scheme: ${scheme ?: url}")
        }
        val actions = actionsFor(sender)
            ?: return errorResponse("No account browser is open")
        uiHandler.post { actions.openExternalUrl(url) }
        return okResponse()
    }

    // ---- Messages ------------------------------------------------------------

    private fun senderJsonFor(
        sender: ContextHandle,
        ext: PanelExtension,
        payload: JSONObject,
    ): JSONObject {
        val supplied = payload.optJSONObject("sender")
        val json = JSONObject()
            .put("id", ext.chromeId ?: ext.id)
            .put("extId", ext.id)
            .put("url", supplied?.optString("url")
                ?.takeIf { it.isNotEmpty() } ?: sender.url)
            .put("frameId", 0)
        if (sender.context == "content") {
            tabInfoObject()?.let { json.put("tab", it) }
        }
        return json
    }

    private fun recipientsLocked(
        extId: String,
        target: String,
        sender: ContextHandle,
        needOnMessage: Boolean,
        needOnConnect: Boolean,
    ): List<ContextHandle> {
        val all = liveContextsLocked(extId)
            .filter { it.instanceId != sender.instanceId }
        val byContext = if (target == "content") {
            // Prefer the account tab's content context.
            val accountView = accountWebViewRef?.get()
            all.filter { it.context == "content" }
                .sortedByDescending { it.webViewRef.get() === accountView }
        } else {
            // Background first, then popup/options.
            all.filter { it.context != "content" }
                .sortedBy { if (it.context == "background") 0 else 1 }
        }
        return byContext.filter {
            (!needOnMessage || it.onMessage) &&
                (!needOnConnect || it.onConnect)
        }
    }

    private fun backgroundExpectedLocked(ext: PanelExtension): Boolean =
        ext.enabled &&
            ExtensionBackgroundConfig.from(ext).hasBackground &&
            backgrounds[ext.id]?.failure == null &&
            backgroundFailures[ext.id] == null

    private fun handleSendMessage(
        sender: ContextHandle,
        ext: PanelExtension,
        requestId: String?,
        payload: JSONObject,
    ): String {
        if (requestId.isNullOrEmpty()) {
            return errorResponse("sendMessage needs a requestId")
        }
        val target = payload.optString("target").ifEmpty { "extension" }
        val externalId = payload.optString("extensionId")
        if (externalId.isNotEmpty() && externalId != ext.id &&
            externalId != ext.chromeId
        ) {
            deliverResult(
                sender, requestId,
                JSONObject().put("ok", false)
                    .put("hasListener", false).put("error", NO_RECEIVER),
            )
            return pendingResponse()
        }
        val message = if (payload.has("message")) {
            payload.opt("message")
        } else {
            JSONObject.NULL
        }
        val channel = ChannelState(
            channelId = requestId,
            extId = ext.id,
            sender = sender,
            requestId = requestId,
            target = target,
            message = message,
            senderJson = senderJsonFor(sender, ext, payload),
        )
        synchronized(lock) {
            channels[channel.channelId] = channel
            val timeout = Runnable {
                synchronized(lock) {
                    if (!channel.done) {
                        finishChannelLocked(
                            channel,
                            JSONObject()
                                .put("ok", false)
                                .put("hasListener", channel.delivered)
                                .put("error", if (channel.delivered) {
                                    PORT_CLOSED
                                } else {
                                    NO_RECEIVER
                                }),
                        )
                    }
                }
            }
            channel.timeoutRunnable = timeout
            uiHandler.postDelayed(timeout, MESSAGE_TIMEOUT_MS)
            if (!tryDeliverChannelLocked(channel)) {
                // No listener yet. Wake/queue for a starting background
                // (runtime.sendMessage to extension contexts); content
                // and settled no-listener cases fail Chrome-style now.
                val anyContext = recipientsLocked(
                    ext.id, target, sender,
                    needOnMessage = false, needOnConnect = false,
                ).isNotEmpty()
                val wakeable = target == "extension" &&
                    backgroundExpectedLocked(ext) &&
                    backgrounds[ext.id]?.ready != true
                if (!wakeable) {
                    val failure = backgroundFailure(ext.id)
                    finishChannelLocked(
                        channel,
                        JSONObject()
                            .put("ok", false)
                            .put("hasListener", false)
                            .put("error", when {
                                target == "extension" && failure != null ->
                                    "$NO_RECEIVER (Background failed: $failure)"
                                anyContext -> NO_RECEIVER
                                else -> NO_RECEIVER
                            }),
                    )
                } else {
                    ensureBackground(null, ext, force = false)
                }
            }
        }
        return pendingResponse()
    }

    /** Returns true when delivered to at least one listener. */
    private fun tryDeliverChannelLocked(channel: ChannelState): Boolean {
        if (channel.done || channel.delivered) return channel.delivered
        val recipients = recipientsLocked(
            channel.extId, channel.target, channel.sender,
            needOnMessage = true, needOnConnect = false,
        )
        if (recipients.isEmpty()) return false
        channel.delivered = true
        val envelope = JSONObject()
            .put("extId", channel.extId)
            .put("channelId", channel.channelId)
            .put("requestId", channel.requestId)
            .put("message", cloneJson(channel.message))
            .put("sender", channel.senderJson)
        for (recipient in recipients) {
            channel.remaining.add(recipient.instanceId)
            evalInContext(
                recipient,
                "window.__maamExtMessage && window.__maamExtMessage(" +
                    "${JSONObject.quote(channel.channelId)}, " +
                    "${JSONObject.quote(envelope.toString())})",
            )
        }
        return true
    }

    private fun handleMessageResponse(
        sender: ContextHandle,
        payload: JSONObject,
        envelopeRequestId: String?,
    ): String {
        // Popup/background shim sends payload.channelId; the content
        // runtime echoes the channel id as the envelope requestId.
        val channelId = payload.optString("channelId")
            .ifEmpty { envelopeRequestId.orEmpty() }
        synchronized(lock) {
            val channel = channels[channelId] ?: return okResponse()
            if (channel.done) return okResponse()
            if (payload.optBoolean("responded", false) ||
                payload.optBoolean("hasResponse", false)
            ) {
                finishChannelLocked(
                    channel,
                    JSONObject()
                        .put("ok", true)
                        .put("hasListener", true)
                        .put("response",
                            if (payload.has("response")) {
                                payload.opt("response")
                            } else {
                                JSONObject.NULL
                            }),
                )
                return okResponse()
            }
            channel.remaining.remove(sender.instanceId)
            if (payload.optBoolean("keepOpen", false)) {
                channel.openHolders.add(sender.instanceId)
            } else {
                channel.openHolders.remove(sender.instanceId)
            }
            maybeFinishChannelWithoutResponseLocked(channel)
        }
        return okResponse()
    }

    private fun maybeFinishChannelWithoutResponseLocked(
        channel: ChannelState,
    ) {
        if (channel.done || !channel.delivered) return
        if (channel.remaining.isEmpty() && channel.openHolders.isEmpty()) {
            finishChannelLocked(
                channel,
                JSONObject()
                    .put("ok", false)
                    .put("hasListener", true)
                    .put("error", PORT_CLOSED),
            )
        }
    }

    private fun finishChannelLocked(
        channel: ChannelState,
        result: JSONObject?,
    ) {
        if (channel.done) return
        channel.done = true
        channels.remove(channel.channelId)
        channel.timeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        if (result != null) {
            deliverResult(channel.sender, channel.requestId, result)
        }
    }

    // ---- Ports -----------------------------------------------------------------

    private fun handleConnect(
        sender: ContextHandle,
        ext: PanelExtension,
        payload: JSONObject,
    ): String {
        val portId = payload.optString("portId")
        val name = payload.optString("name")
        val target = payload.optString("target").ifEmpty { "extension" }
        if (portId.isEmpty()) return errorResponse("connect needs a portId")
        synchronized(lock) {
            if (tryOpenPortLocked(portId, ext.id, sender, name, target)) {
                return okResponse()
            }
            val wakeable = target == "extension" &&
                backgroundExpectedLocked(ext) &&
                backgrounds[ext.id]?.ready != true
            if (!wakeable) {
                // Sync no-receiver: the content runtime treats
                // {ok:false}/{hasListener:false} as a disconnected
                // port; the popup/background shim does the same.
                val failure = backgroundFailure(ext.id)
                return JSONObject()
                    .put("ok", false)
                    .put("hasListener", false)
                    .put("error",
                        if (target == "extension" && failure != null) {
                            "$NO_RECEIVER (Background failed: $failure)"
                        } else {
                            NO_RECEIVER
                        })
                    .toString()
            }
            val pending = PendingPort(portId, ext.id, sender, name, target)
            val timeout = Runnable {
                synchronized(lock) {
                    if (pendingPorts.remove(portId) != null) {
                        deliverPortDisconnect(sender, portId, NO_RECEIVER)
                    }
                }
            }
            pending.timeoutRunnable = timeout
            pendingPorts[portId] = pending
            uiHandler.postDelayed(timeout, WAKEUP_TIMEOUT_MS)
            ensureBackground(null, ext, force = false)
        }
        return okResponse()
    }

    private fun tryOpenPortLocked(
        portId: String,
        extId: String,
        sender: ContextHandle,
        name: String,
        target: String,
    ): Boolean {
        val recipient = recipientsLocked(
            extId, target, sender,
            needOnMessage = false, needOnConnect = true,
        ).firstOrNull() ?: return false
        ports[portId] = PortState(
            portId, extId, sender.instanceId, recipient.instanceId)
        val ext = registry[extId]
        val senderJson = JSONObject()
            .put("id", ext?.chromeId ?: extId)
            .put("extId", extId)
            .put("url", sender.url)
            .put("frameId", 0)
        if (sender.context == "content") {
            tabInfoObject()?.let { senderJson.put("tab", it) }
        }
        evalInContext(
            recipient,
            "window.__maamExtPortOpen && window.__maamExtPortOpen(" +
                "${JSONObject.quote(portId)}, ${JSONObject.quote(name)}, " +
                "${JSONObject.quote(senderJson.toString())})",
        )
        return true
    }

    private fun handlePortMessage(
        sender: ContextHandle,
        payload: JSONObject,
    ): String {
        val portId = payload.optString("portId")
        synchronized(lock) {
            val port = ports[portId]
                ?: return errorResponse("Unknown port")
            val otherInstance = when (sender.instanceId) {
                port.aInstance -> port.bInstance
                port.bInstance -> port.aInstance
                else -> return errorResponse("Port does not belong to sender")
            }
            val other = findContextLocked(otherInstance)
                ?: return errorResponse("Port receiver is gone")
            val message = if (payload.has("message")) {
                payload.opt("message")
            } else {
                JSONObject.NULL
            }
            evalInContext(
                other,
                "window.__maamExtPortMessage && " +
                    "window.__maamExtPortMessage(" +
                    "${JSONObject.quote(portId)}, " +
                    "${JSONObject.quote(jsonValueToString(message))})",
            )
        }
        return okResponse()
    }

    private fun handlePortDisconnect(
        sender: ContextHandle,
        payload: JSONObject,
    ): String {
        val portId = payload.optString("portId")
        synchronized(lock) {
            val pending = pendingPorts.remove(portId)
            if (pending != null) {
                pending.timeoutRunnable?.let {
                    uiHandler.removeCallbacks(it)
                }
                return okResponse()
            }
            val port = ports[portId] ?: return okResponse()
            val otherInstance = when (sender.instanceId) {
                port.aInstance -> port.bInstance
                port.bInstance -> port.aInstance
                else -> return okResponse()
            }
            ports.remove(portId)
            findContextLocked(otherInstance)?.let { other ->
                deliverPortDisconnect(other, portId, null)
            }
        }
        return okResponse()
    }

    /** A context registered: retry queued messages/ports for its extension. */
    private fun flushQueuedLocked(extId: String) {
        for (channel in channels.values.toList()) {
            if (channel.extId == extId && !channel.done &&
                !channel.delivered
            ) {
                tryDeliverChannelLocked(channel)
            }
        }
        for (pending in pendingPorts.values.toList()) {
            if (pending.extId != extId) continue
            if (tryOpenPortLocked(
                    pending.portId, extId, pending.sender,
                    pending.name, pending.target,
                )
            ) {
                pendingPorts.remove(pending.portId)
                pending.timeoutRunnable?.let {
                    uiHandler.removeCallbacks(it)
                }
            }
        }
    }

    // ---- Shared storage ---------------------------------------------------------
    // One native store per extension: local+sync persisted as JSON under
    // extensionsRoot/.maam-runtime/<extId>/, session memory-only,
    // managed empty/read-only. Every write broadcasts storageChanged
    // to all contexts of the extension, content included.

    private fun runtimeDirLocked(extId: String): File? {
        val root = extensionsRoot ?: return null
        if (!extId.matches(Regex("[A-Za-z0-9._-]+")) ||
            extId.contains("..")
        ) {
            return null
        }
        val dir = File(File(root, ".maam-runtime"), extId)
        return try {
            val canonical = dir.canonicalFile
            val runtimeRoot = File(root, ".maam-runtime").canonicalFile
            if (canonical.path.startsWith(
                    runtimeRoot.path + File.separator)
            ) canonical else null
        } catch (_: Exception) {
            null
        }
    }

    private fun writeJsonFileAtomic(file: File, json: JSONObject) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            // Storage stays in the in-memory cache for this process.
        }
    }

    private fun readJsonFile(file: File): JSONObject? = try {
        if (file.isFile && file.length() <= STORAGE_LOCAL_CAP) {
            JSONObject(file.readText(Charsets.UTF_8))
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    private fun storageAreaLocked(extId: String, area: String): JSONObject {
        val areas = storageCache.getOrPut(extId) { mutableMapOf() }
        areas[area]?.let { return it }
        val loaded = if (area == "local" || area == "sync") {
            runtimeDirLocked(extId)?.let { dir ->
                readJsonFile(File(dir, "storage-$area.json"))
            } ?: JSONObject()
        } else {
            JSONObject()
        }
        areas[area] = loaded
        return loaded
    }

    private fun persistStorageLocked(extId: String, area: String) {
        if (area != "local" && area != "sync") return
        val dir = runtimeDirLocked(extId) ?: return
        writeJsonFileAtomic(
            File(dir, "storage-$area.json"),
            storageAreaLocked(extId, area),
        )
    }

    private fun broadcastStorageChangedLocked(
        extId: String,
        area: String,
        changes: JSONObject,
    ) {
        if (changes.length() == 0) return
        val payload = JSONObject()
            .put("changes", changes)
            .put("areaName", area)
        for (handle in liveContextsLocked(extId)) {
            deliverEvent(handle, "storageChanged", payload)
        }
    }

    private fun validArea(payload: JSONObject): String? =
        payload.optString("area")
            .ifEmpty { payload.optString("areaName") }
            .takeIf {
                it in listOf("local", "sync", "session", "managed")
            }

    private fun handleStorageGet(extId: String, payload: JSONObject): String {
        val area = validArea(payload)
            ?: return errorResponse("Unknown storage area")
        if (area == "managed") return okResponse(JSONObject())
        synchronized(lock) {
            val all = storageAreaLocked(extId, area)
            val keys = if (payload.has("keys")) payload.opt("keys") else null
            val result = JSONObject()
            when (keys) {
                null, JSONObject.NULL -> {
                    val names = all.keys()
                    while (names.hasNext()) {
                        val key = names.next()
                        result.put(key, cloneJson(all.opt(key)))
                    }
                }
                is String -> {
                    if (all.has(keys)) {
                        result.put(keys, cloneJson(all.opt(keys)))
                    }
                }
                is JSONArray -> {
                    for (i in 0 until keys.length()) {
                        val key = keys.optString(i)
                        if (key.isNotEmpty() && all.has(key)) {
                            result.put(key, cloneJson(all.opt(key)))
                        }
                    }
                }
                is JSONObject -> {
                    val names = keys.keys()
                    while (names.hasNext()) {
                        val key = names.next()
                        result.put(
                            key,
                            if (all.has(key)) cloneJson(all.opt(key))
                            else cloneJson(keys.opt(key)),
                        )
                    }
                }
                else -> return errorResponse("Invalid storage keys")
            }
            return okResponse(result)
        }
    }

    private fun handleStorageSet(
        extId: String,
        payload: JSONObject,
        seed: Boolean,
    ): String {
        val area = validArea(payload)
            ?: return errorResponse("Unknown storage area")
        if (area == "managed") {
            return errorResponse("Managed storage is read-only")
        }
        val items = payload.optJSONObject("items")
            ?: return errorResponse("storage set needs items")
        synchronized(lock) {
            val all = storageAreaLocked(extId, area)
            if (seed && all.length() > 0) {
                return okResponse(JSONObject().put("seeded", false))
            }
            // Quota check against the post-write size, Chrome-style.
            val merged = JSONObject(all.toString())
            val names = items.keys()
            while (names.hasNext()) {
                val key = names.next()
                val value = items.opt(key)
                if (value == null || value == JSONObject.NULL &&
                    !items.has(key)
                ) {
                    continue
                }
                if (!seed && area == "sync") {
                    val itemSize = key.length +
                        jsonValueToString(value).length
                    if (itemSize > STORAGE_SYNC_ITEM_CAP) {
                        return errorResponse(
                            "QUOTA_BYTES_PER_ITEM quota exceeded")
                    }
                }
                merged.put(key, cloneJson(value))
            }
            val cap = when {
                seed -> STORAGE_LOCAL_CAP
                area == "sync" -> STORAGE_SYNC_CAP
                else -> STORAGE_LOCAL_CAP
            }
            if (merged.toString().length > cap) {
                return errorResponse("QUOTA_BYTES quota exceeded")
            }
            val changes = JSONObject()
            val itemNames = items.keys()
            while (itemNames.hasNext()) {
                val key = itemNames.next()
                val change = JSONObject()
                if (all.has(key)) {
                    change.put("oldValue", cloneJson(all.opt(key)))
                }
                change.put("newValue", cloneJson(items.opt(key)))
                changes.put(key, change)
                all.put(key, cloneJson(items.opt(key)))
            }
            persistStorageLocked(extId, area)
            if (!seed) broadcastStorageChangedLocked(extId, area, changes)
            return okResponse(
                if (seed) JSONObject().put("seeded", true) else null)
        }
    }

    private fun handleStorageRemove(
        extId: String,
        payload: JSONObject,
    ): String {
        val area = validArea(payload)
            ?: return errorResponse("Unknown storage area")
        if (area == "managed") {
            return errorResponse("Managed storage is read-only")
        }
        val keys = payload.optJSONArray("keys") ?: JSONArray()
        synchronized(lock) {
            val all = storageAreaLocked(extId, area)
            val changes = JSONObject()
            for (i in 0 until keys.length()) {
                val key = keys.optString(i)
                if (key.isEmpty() || !all.has(key)) continue
                changes.put(
                    key,
                    JSONObject().put("oldValue", cloneJson(all.opt(key))),
                )
                all.remove(key)
            }
            persistStorageLocked(extId, area)
            broadcastStorageChangedLocked(extId, area, changes)
        }
        return okResponse()
    }

    private fun handleStorageClear(extId: String, payload: JSONObject): String {
        val area = validArea(payload)
            ?: return errorResponse("Unknown storage area")
        if (area == "managed") {
            return errorResponse("Managed storage is read-only")
        }
        synchronized(lock) {
            val all = storageAreaLocked(extId, area)
            val changes = JSONObject()
            val names = all.keys()
            while (names.hasNext()) {
                val key = names.next()
                changes.put(
                    key,
                    JSONObject().put("oldValue", cloneJson(all.opt(key))),
                )
            }
            storageCache[extId]?.put(area, JSONObject())
            persistStorageLocked(extId, area)
            broadcastStorageChangedLocked(extId, area, changes)
        }
        return okResponse()
    }

    // ---- Meta (version / action state / alarms), persisted ---------------------

    private fun loadMetaLocked(extId: String): JSONObject {
        metaCache[extId]?.let { return it }
        val loaded = runtimeDirLocked(extId)?.let { dir ->
            readJsonFile(File(dir, "meta.json"))
        } ?: JSONObject()
        metaCache[extId] = loaded
        return loaded
    }

    private fun saveMetaLocked(extId: String) {
        val dir = runtimeDirLocked(extId) ?: return
        writeJsonFileAtomic(File(dir, "meta.json"), loadMetaLocked(extId))
    }

    private fun actionKindForMethod(method: String): String = when (method) {
        "setBadgeText", "getBadgeText" -> "badgeText"
        "setBadgeBackgroundColor", "getBadgeBackgroundColor" ->
            "badgeBackgroundColor"
        "setBadgeTextColor", "getBadgeTextColor" -> "badgeTextColor"
        "setTitle", "getTitle" -> "title"
        "setIcon" -> "icon"
        "setPopup", "getPopup" -> "popup"
        "enable", "disable", "isEnabled" -> "enabled"
        else -> method
    }

    private fun handleActionSet(extId: String, payload: JSONObject): String {
        // Popup/background: {kind, value}. Content runtime:
        // {action, method, details, ...details}.
        val method = payload.optString("method")
        val kind = payload.optString("kind")
            .ifEmpty { actionKindForMethod(method) }
        if (kind.isEmpty()) return errorResponse("actionSet needs a kind")
        val value = payload.optJSONObject("value")
            ?: payload.optJSONObject("details")
            ?: payload
        synchronized(lock) {
            val meta = loadMetaLocked(extId)
            val action = meta.optJSONObject("action") ?: JSONObject()
            val stored: Any? = when (kind) {
                "badgeText" -> value.optString("text")
                "badgeBackgroundColor" -> value.opt("color")
                "badgeTextColor" -> value.opt("color")
                "title" -> value.optString("title")
                "icon" -> value.opt("path")
                "popup" -> value.optString("popup")
                "enabled" -> when (method) {
                    "enable" -> true
                    "disable" -> false
                    else -> value.optBoolean("enabled", true)
                }
                else -> cloneJson(value)
            }
            action.put(kind, stored ?: JSONObject.NULL)
            meta.put("action", action)
            actionCache[extId] = action
            saveMetaLocked(extId)
        }
        onActionChanged?.invoke(extId)
        return okResponse()
    }

    private fun handleActionGet(
        ext: PanelExtension,
        payload: JSONObject,
    ): String {
        val kind = payload.optString("kind")
            .ifEmpty { actionKindForMethod(payload.optString("method")) }
        val value = actionValue(ext.id, kind)
        return okResponse(value ?: JSONObject.NULL)
    }

    /** Stored action value (badgeText/title/...) for panel rendering. */
    fun actionValue(extId: String, kind: String): Any? =
        synchronized(lock) {
            val action = actionCache[extId]
                ?: loadMetaLocked(extId).optJSONObject("action")
            if (action != null) actionCache[extId] = action
            val value = action?.opt(kind)
            if (value == JSONObject.NULL) null else cloneJson(value)
        }

    // ---- Alarms ------------------------------------------------------------------

    private fun alarmKey(extId: String, name: String) = "$extId\u0000$name"

    private fun loadAlarmsLocked(extId: String) {
        if (!alarmsLoadedFor.add(extId)) return
        val stored = loadMetaLocked(extId).optJSONArray("alarms") ?: return
        for (i in 0 until stored.length()) {
            val item = stored.optJSONObject(i) ?: continue
            val name = item.optString("name")
            val whenMs = item.optLong("scheduledTime", 0L)
            if (whenMs <= 0L) continue
            val period = if (item.has("periodInMinutes") &&
                !item.isNull("periodInMinutes")
            ) {
                item.optDouble("periodInMinutes")
            } else {
                null
            }
            val alarm = AlarmState(extId, name, whenMs, period)
            alarms[alarmKey(extId, name)] = alarm
            scheduleAlarmLocked(alarm)
        }
    }

    private fun persistAlarmsLocked(extId: String) {
        val array = JSONArray()
        for (alarm in alarms.values.filter { it.extId == extId }) {
            val item = JSONObject()
                .put("name", alarm.name)
                .put("scheduledTime", alarm.scheduledTimeMs)
            alarm.periodMinutes?.let { item.put("periodInMinutes", it) }
            array.put(item)
        }
        loadMetaLocked(extId).put("alarms", array)
        saveMetaLocked(extId)
    }

    private fun scheduleAlarmLocked(alarm: AlarmState) {
        alarm.runnable?.let { uiHandler.removeCallbacks(it) }
        val delay = (alarm.scheduledTimeMs - System.currentTimeMillis())
            .coerceAtLeast(0L)
        val runnable = Runnable { fireAlarm(alarm) }
        alarm.runnable = runnable
        uiHandler.postDelayed(runnable, delay)
    }

    private fun fireAlarm(alarm: AlarmState) {
        synchronized(lock) {
            val current = alarms[alarmKey(alarm.extId, alarm.name)]
            if (current !== alarm) return
            val ext = registry[alarm.extId]
            if (ext == null || !ext.enabled) {
                alarms.remove(alarmKey(alarm.extId, alarm.name))
                persistAlarmsLocked(alarm.extId)
                return
            }
            val period = alarm.periodMinutes
            if (period != null && period > 0) {
                val periodMs = (period * 60_000).toLong()
                    .coerceAtLeast(30_000L)
                var next = alarm.scheduledTimeMs + periodMs
                val now = System.currentTimeMillis()
                while (next <= now) next += periodMs
                alarm.scheduledTimeMs = next
                scheduleAlarmLocked(alarm)
            } else {
                alarms.remove(alarmKey(alarm.extId, alarm.name))
            }
            persistAlarmsLocked(alarm.extId)
            val payload = JSONObject()
                .put("name", alarm.name)
                .put("scheduledTime", System.currentTimeMillis())
            alarm.periodMinutes?.let { payload.put("periodInMinutes", it) }
            val targets = liveContextsLocked(alarm.extId)
            if (targets.isEmpty() && ext != null) {
                // Wake the background; deliver once it registers by
                // re-firing through a short delayed retry below.
                ensureBackground(null, ext, force = false)
                uiHandler.postDelayed({
                    synchronized(lock) {
                        val retryTargets = liveContextsLocked(alarm.extId)
                        for (handle in retryTargets) {
                            deliverEvent(handle, "alarm", payload)
                        }
                    }
                }, 3_000L)
            } else {
                for (handle in targets) {
                    deliverEvent(handle, "alarm", payload)
                }
            }
        }
    }

    private fun cancelAlarmsLocked(extId: String, persist: Boolean) {
        val mine = alarms.values.filter { it.extId == extId }
        for (alarm in mine) {
            alarm.runnable?.let { uiHandler.removeCallbacks(it) }
            alarms.remove(alarmKey(extId, alarm.name))
        }
        alarmsLoadedFor.remove(extId)
        if (persist) persistAlarmsLocked(extId)
    }

    private fun alarmJson(alarm: AlarmState): JSONObject {
        val json = JSONObject()
            .put("name", alarm.name)
            .put("scheduledTime", alarm.scheduledTimeMs)
        alarm.periodMinutes?.let { json.put("periodInMinutes", it) }
        return json
    }

    private fun handleAlarmsCreate(extId: String, payload: JSONObject): String {
        val name = payload.optString("name")
        val info = payload.optJSONObject("alarmInfo") ?: payload
        val now = System.currentTimeMillis()
        val whenMs = when {
            info.has("when") -> info.optLong("when")
            info.has("delayInMinutes") -> now +
                (info.optDouble("delayInMinutes") * 60_000).toLong()
            info.has("periodInMinutes") -> now +
                (info.optDouble("periodInMinutes") * 60_000).toLong()
            else -> now
        }
        val period = if (info.has("periodInMinutes")) {
            info.optDouble("periodInMinutes")
                .coerceAtLeast(0.5)
        } else {
            null
        }
        synchronized(lock) {
            loadAlarmsLocked(extId)
            val alarm = AlarmState(
                extId, name, whenMs.coerceAtLeast(now), period)
            alarms[alarmKey(extId, name)] = alarm
            scheduleAlarmLocked(alarm)
            persistAlarmsLocked(extId)
        }
        return okResponse()
    }

    private fun handleAlarmsGet(extId: String, payload: JSONObject): String {
        val name = payload.optString("name")
        synchronized(lock) {
            loadAlarmsLocked(extId)
            val alarm = alarms[alarmKey(extId, name)]
            return okResponse(
                if (alarm == null) JSONObject.NULL else alarmJson(alarm))
        }
    }

    private fun handleAlarmsGetAll(extId: String): String {
        synchronized(lock) {
            loadAlarmsLocked(extId)
            val array = JSONArray()
            for (alarm in alarms.values.filter { it.extId == extId }) {
                array.put(alarmJson(alarm))
            }
            return okResponse(array)
        }
    }

    private fun handleAlarmsClear(extId: String, payload: JSONObject): String {
        val name = payload.optString("name")
        synchronized(lock) {
            loadAlarmsLocked(extId)
            val alarm = alarms.remove(alarmKey(extId, name))
            alarm?.runnable?.let { uiHandler.removeCallbacks(it) }
            persistAlarmsLocked(extId)
            return okResponse(alarm != null)
        }
    }

    private fun handleAlarmsClearAll(extId: String): String {
        synchronized(lock) {
            loadAlarmsLocked(extId)
            val had = alarms.values.any { it.extId == extId }
            cancelAlarmsLocked(extId, persist = true)
            alarmsLoadedFor.add(extId)
            return okResponse(had)
        }
    }

    // ---- Tabs (the single open account tab) --------------------------------------

    private fun tabInfoObject(): JSONObject? {
        val actions = synchronized(lock) { accountActions } ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try {
                JSONObject(actions.tabInfoJson())
            } catch (_: Exception) {
                null
            }
        }
        var result: JSONObject? = null
        val latch = CountDownLatch(1)
        uiHandler.post {
            result = try {
                JSONObject(actions.tabInfoJson())
            } catch (_: Exception) {
                null
            }
            latch.countDown()
        }
        try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return result
    }

    private fun handleTabsQuery(payload: JSONObject): String {
        val tab = tabInfoObject() ?: return okResponse(JSONArray())
        val query = payload.optJSONObject("queryInfo") ?: JSONObject()
        val urlPattern = query.optString("url")
        if (urlPattern.isNotEmpty()) {
            val tabUrl = tab.optString("url")
            val matches = urlPattern == "<all_urls>" ||
                matchPatternMatches(urlPattern, tabUrl)
            if (!matches) return okResponse(JSONArray())
        }
        return okResponse(JSONArray().put(tab))
    }

    /** Minimal Chrome match-pattern check for tabs.query({url}). */
    private fun matchPatternMatches(pattern: String, url: String): Boolean {
        if (pattern == "*://*/*" || pattern == "<all_urls>") return true
        return try {
            val regex = pattern
                .replace(".", "\\.")
                .replace("*", ".*")
            Regex("^$regex$").matches(url)
        } catch (_: Exception) {
            false
        }
    }

    private fun handleTabsGet(payload: JSONObject): String {
        val tab = tabInfoObject()
            ?: return errorResponse("No account tab is open")
        val tabId = payload.optInt("tabId", 1)
        if (tabId != 1 && tabId != tab.optInt("id", 1)) {
            return errorResponse("No tab with id: $tabId")
        }
        return okResponse(tab)
    }

    private fun openUrlForExtension(
        sender: ContextHandle,
        ext: PanelExtension,
        url: String,
    ): String? {
        if (url.isEmpty()) return null
        val actions = actionsFor(sender)
            ?: return "No account browser is open"
        val extensionPrefix = "https://${ExtensionFiles.HOST}/${ext.id}/"
        val chromePrefix = "chrome-extension://"
        when {
            url.startsWith(extensionPrefix) -> {
                val path = url.removePrefix(extensionPrefix)
                    .substringBefore('?').substringBefore('#')
                uiHandler.post {
                    actions.openExtensionPage(
                        ext.id, path, path == ext.optionsPath)
                }
            }
            url.startsWith(chromePrefix) -> {
                val rest = url.removePrefix(chromePrefix)
                val path = rest.substringAfter('/', "")
                    .substringBefore('?').substringBefore('#')
                if (path.isEmpty()) return "Invalid extension URL"
                uiHandler.post {
                    actions.openExtensionPage(
                        ext.id, path, path == ext.optionsPath)
                }
            }
            url.startsWith("https://") || url.startsWith("http://") ||
                url.startsWith("mailto:") || url.startsWith("tel:") -> {
                uiHandler.post { actions.openExternalUrl(url) }
            }
            else -> return "Unsupported URL: $url"
        }
        return null
    }

    private fun handleTabsCreate(
        sender: ContextHandle,
        ext: PanelExtension,
        payload: JSONObject,
    ): String {
        val properties = payload.optJSONObject("properties") ?: payload
        val url = properties.optString("url")
        openUrlForExtension(sender, ext, url)?.let {
            return errorResponse(it)
        }
        val tab = tabInfoObject() ?: JSONObject()
            .put("id", 1).put("windowId", 1).put("active", true)
        if (url.isNotEmpty()) tab.put("url", url)
        return okResponse(tab)
    }

    private fun handleTabsUpdate(
        sender: ContextHandle,
        ext: PanelExtension,
        payload: JSONObject,
    ): String {
        val tab = tabInfoObject()
            ?: return errorResponse("No account tab is open")
        val properties = payload.optJSONObject("properties") ?: payload
        val url = properties.optString("url")
        if (url.isNotEmpty()) {
            // Like the old popup shim: navigation requests open outside
            // the account page instead of hijacking the signed-in tab.
            openUrlForExtension(sender, ext, url)?.let {
                return errorResponse(it)
            }
            tab.put("url", url)
        }
        return okResponse(tab)
    }

    private fun handleTabsReload(): String {
        val actions = synchronized(lock) { accountActions }
            ?: return errorResponse("No account tab is open")
        actions.evalInAccountPage("location.reload()") { }
        return okResponse()
    }

    // ---- Scripting into the account page ------------------------------------------
    // Uses the content runtime helpers:
    // __maamBrowserExtensions.evalExtensionCode(extId, requestId, code, argsJson)
    // __maamBrowserExtensions.insertExtensionCss(extId, requestId, css, cssId)
    // __maamBrowserExtensions.removeExtensionCss(extId, requestId, css, cssId)
    // Responses land in __maamBrowserExtensions.responses[requestId]
    // as a JSON string; poll like the old popup bridge did.

    private fun handleScripting(
        sender: ContextHandle,
        ext: PanelExtension,
        requestId: String?,
        payload: JSONObject,
    ): String {
        if (requestId.isNullOrEmpty()) {
            return errorResponse("scripting needs a requestId")
        }
        val operation = payload.optString("operation")
        val actions = synchronized(lock) { accountActions }
        if (actions == null) {
            deliverResult(
                sender, requestId,
                JSONObject().put("ok", false)
                    .put("error", "No account tab is open"),
            )
            return pendingResponse()
        }
        val root = synchronized(lock) { extensionsRoot }
        val files = payload.optJSONArray("files")
        val fileList = if (files == null) emptyList() else
            (0 until files.length()).map { files.optString(it) }
                .filter { it.isNotEmpty() }
        when (operation) {
            "executeScript" -> {
                val argsJson = (payload.optJSONArray("args") ?: JSONArray())
                    .toString()
                if (fileList.isNotEmpty()) {
                    if (root == null) {
                        deliverScriptingError(
                            sender, requestId, "Extension folder unknown")
                        return pendingResponse()
                    }
                    runScriptFiles(
                        sender, ext, requestId, actions, root,
                        fileList, 0, null,
                    )
                } else {
                    val code = payload.optString("code")
                    evalExtensionCode(
                        sender, ext, requestId, actions, code, argsJson)
                }
            }
            "insertCSS", "removeCSS" -> {
                var css = payload.optString("css")
                if (fileList.isNotEmpty()) {
                    if (root == null) {
                        deliverScriptingError(
                            sender, requestId, "Extension folder unknown")
                        return pendingResponse()
                    }
                    val parts = mutableListOf<String>()
                    for (file in fileList) {
                        val text = ExtensionFiles.readText(root, ext.id, file)
                        if (text == null) {
                            deliverScriptingError(
                                sender, requestId,
                                "Extension file not found: $file")
                            return pendingResponse()
                        }
                        parts.add(text)
                    }
                    css = parts.joinToString("\n")
                }
                val cssId = payload.optString("cssId")
                    .ifEmpty { "maam-css-" + css.hashCode().toString(16) }
                val helper = if (operation == "insertCSS") {
                    "insertExtensionCss"
                } else {
                    "removeExtensionCss"
                }
                val script = "(() => { const root = " +
                    "window.__maamBrowserExtensions; " +
                    "if (!root || typeof root.$helper !== 'function') " +
                    "return false; root.$helper(" +
                    "${JSONObject.quote(ext.id)}, " +
                    "${JSONObject.quote(requestId)}, " +
                    "${JSONObject.quote(css)}, " +
                    "${JSONObject.quote(cssId)}); return true; })()"
                evalAndPoll(sender, requestId, actions, script)
            }
            else -> return errorResponse(
                "Unsupported scripting operation: $operation")
        }
        return pendingResponse()
    }

    private fun deliverScriptingError(
        sender: ContextHandle,
        requestId: String,
        message: String,
    ) {
        deliverResult(
            sender, requestId,
            JSONObject().put("ok", false).put("error", message),
        )
    }

    private fun runScriptFiles(
        sender: ContextHandle,
        ext: PanelExtension,
        requestId: String,
        actions: ExtensionHostActions,
        root: File,
        files: List<String>,
        index: Int,
        lastResult: Any?,
    ) {
        if (index >= files.size) {
            deliverResult(
                sender, requestId,
                JSONObject().put("ok", true)
                    .put("result", lastResult ?: JSONObject.NULL),
            )
            return
        }
        val code = ExtensionFiles.readText(root, ext.id, files[index])
        if (code == null) {
            deliverScriptingError(
                sender, requestId,
                "Extension file not found: ${files[index]}")
            return
        }
        val fileRequestId = "$requestId-file-$index"
        val script = extensionCodeScript(ext.id, fileRequestId, code, "[]")
        evalAndPoll(sender, fileRequestId, actions, script) { result ->
            if (result.optBoolean("ok", false)) {
                runScriptFiles(
                    sender, ext, requestId, actions, root, files,
                    index + 1,
                    if (result.has("result")) result.opt("result") else null,
                )
            } else {
                deliverResult(sender, requestId, result)
            }
        }
    }

    private fun extensionCodeScript(
        extId: String,
        requestId: String,
        code: String,
        argsJson: String,
    ): String =
        "(() => { const root = window.__maamBrowserExtensions; " +
            "if (!root || typeof root.evalExtensionCode !== 'function') " +
            "return false; root.evalExtensionCode(" +
            "${JSONObject.quote(extId)}, ${JSONObject.quote(requestId)}, " +
            "${JSONObject.quote(code)}, ${JSONObject.quote(argsJson)}); " +
            "return true; })()"

    private fun evalExtensionCode(
        sender: ContextHandle,
        ext: PanelExtension,
        requestId: String,
        actions: ExtensionHostActions,
        code: String,
        argsJson: String,
    ) {
        evalAndPoll(
            sender, requestId, actions,
            extensionCodeScript(ext.id, requestId, code, argsJson),
        )
    }

    private fun evalAndPoll(
        sender: ContextHandle,
        requestId: String,
        actions: ExtensionHostActions,
        script: String,
        onResult: ((JSONObject) -> Unit)? = null,
    ) {
        actions.evalInAccountPage(script) { raw ->
            if (raw == "false") {
                val result = JSONObject().put("ok", false).put(
                    "error",
                    "Content runtime helper unavailable in the account " +
                        "page (content script not running there?)",
                )
                if (onResult != null) onResult(result)
                else deliverResult(sender, requestId, result)
                return@evalInAccountPage
            }
            pollAccountResponse(sender, requestId, actions, 0, onResult)
        }
    }

    private fun pollAccountResponse(
        sender: ContextHandle,
        requestId: String,
        actions: ExtensionHostActions,
        attempt: Int,
        onResult: ((JSONObject) -> Unit)?,
    ) {
        if (attempt > 100) {
            val result = JSONObject().put("ok", false).put(
                "error",
                "No response from the account page " +
                    "(content script not running there?)",
            )
            if (onResult != null) onResult(result)
            else deliverResult(sender, requestId, result)
            return
        }
        val quotedId = JSONObject.quote(requestId)
        val script = "(() => { const root = window.__maamBrowserExtensions; " +
            "if (!root || !root.responses || " +
            "!($quotedId in root.responses)) return null; " +
            "const value = root.responses[$quotedId]; " +
            "delete root.responses[$quotedId]; return value; })()"
        actions.evalInAccountPage(script) { raw ->
            val payloadJson = decodeEvalStringResult(raw)
            if (payloadJson != null) {
                val result = try {
                    JSONObject(payloadJson)
                } catch (_: Exception) {
                    JSONObject().put("ok", true)
                        .put("result", payloadJson)
                }
                if (onResult != null) onResult(result)
                else deliverResult(sender, requestId, result)
            } else {
                uiHandler.postDelayed(
                    {
                        pollAccountResponse(
                            sender, requestId, actions,
                            attempt + 1, onResult,
                        )
                    },
                    100L,
                )
            }
        }
    }

    /** evaluateJavascript returns JSON-encoded values; unwrap a string. */
    private fun decodeEvalStringResult(raw: String?): String? {
        if (raw.isNullOrEmpty() || raw == "null") return null
        return try {
            JSONTokener(raw).nextValue() as? String
        } catch (_: Exception) {
            null
        }
    }

    // ---- Native fetch proxy (popup/background CORS bypass) -----------------------
    // Public http/https only, credentials stripped (Authorization/Cookie
    // dropped, no cookie jar), private/loopback/link-local/reserved
    // targets refused after DNS resolution, redirects validated hop by
    // hop, bodies capped. Note: HttpURLConnection re-resolves DNS at
    // connect time, so a hostile DNS answer flipping between check and
    // connect (rebinding) is not fully excluded.

    private fun handleFetch(
        sender: ContextHandle,
        requestId: String?,
        payload: JSONObject,
    ): String {
        if (sender.context != "popup" && sender.context != "background") {
            return errorResponse(
                "Native fetch proxy is only available to popup/background")
        }
        if (requestId.isNullOrEmpty()) {
            return errorResponse("fetch needs a requestId")
        }
        val request = payload.optJSONObject("request")
            ?: return errorResponse("fetch needs a request")
        fetchExecutor.execute {
            val result = try {
                performFetch(request)
            } catch (t: Throwable) {
                JSONObject().put("ok", false)
                    .put("error", t.message ?: "Failed to fetch")
            }
            deliverResult(sender, requestId, result)
        }
        return pendingResponse()
    }

    private fun performFetch(request: JSONObject): JSONObject {
        var urlText = request.optString("url")
        var method = request.optString("method").ifEmpty { "GET" }
            .uppercase()
        val redirectMode = request.optString("redirect")
            .ifEmpty { "follow" }
        val headers = mutableMapOf<String, String>()
        val rawHeaders = request.optJSONObject("headers")
        if (rawHeaders != null) {
            val names = rawHeaders.keys()
            while (names.hasNext()) {
                val name = names.next()
                if (isStrippedFetchHeader(name)) continue
                headers[name] = rawHeaders.optString(name)
            }
        }
        var body: ByteArray? = null
        val bodyBase64 = request.optString("bodyBase64")
        if (bodyBase64.isNotEmpty() && method != "GET" && method != "HEAD") {
            body = try {
                Base64.decode(bodyBase64, Base64.DEFAULT)
            } catch (_: Exception) {
                throw IllegalArgumentException("Invalid request body")
            }
            if ((body?.size ?: 0) > FETCH_MAX_BYTES) {
                throw IllegalArgumentException("Request body too large")
            }
        }
        var redirects = 0
        while (true) {
            val url = validatePublicUrl(urlText)
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 30_000
                connection.requestMethod = method
                connection.useCaches = false
                for ((name, value) in headers) {
                    try {
                        connection.setRequestProperty(name, value)
                    } catch (_: Exception) {
                        // Restricted header name; skip it.
                    }
                }
                if (body != null) {
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                }
                val status = connection.responseCode
                val location = connection.getHeaderField("Location")
                val isRedirect = status in listOf(301, 302, 303, 307, 308) &&
                    !location.isNullOrEmpty()
                if (isRedirect && redirectMode == "follow") {
                    if (++redirects > 10) {
                        throw IllegalStateException("Too many redirects")
                    }
                    urlText = URL(url, location).toString()
                    if (status == 303 ||
                        (status in listOf(301, 302) && method == "POST")
                    ) {
                        if (method != "HEAD") method = "GET"
                        body = null
                        headers.keys.removeAll {
                            it.equals("Content-Type", ignoreCase = true) ||
                                it.equals("Content-Length", ignoreCase = true)
                        }
                    }
                    continue
                }
                if (isRedirect && redirectMode == "error") {
                    throw IllegalStateException("Redirect not allowed")
                }
                val responseHeaders = JSONObject()
                for ((name, values) in connection.headerFields) {
                    if (name.isNullOrEmpty()) continue
                    if (name.equals("Set-Cookie", ignoreCase = true)) {
                        continue
                    }
                    val array = JSONArray()
                    for (value in values) array.put(value)
                    responseHeaders.put(name, array)
                }
                val stream = try {
                    if (status >= 400) connection.errorStream
                    else connection.inputStream
                } catch (_: Exception) {
                    connection.errorStream
                }
                val bytes = if (stream == null || method == "HEAD" ||
                    status == 204 || status == 304
                ) {
                    ByteArray(0)
                } else {
                    stream.use { input ->
                        val buffer = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            buffer.write(chunk, 0, read)
                            if (buffer.size() > FETCH_MAX_BYTES) {
                                throw IllegalStateException(
                                    "Response body too large")
                            }
                        }
                        buffer.toByteArray()
                    }
                }
                return JSONObject()
                    .put("ok", true)
                    .put(
                        "result",
                        JSONObject()
                            .put("status", status)
                            .put("statusText",
                                connection.responseMessage ?: "")
                            .put("url", urlText)
                            .put("redirected", redirects > 0)
                            .put("headers", responseHeaders)
                            .put(
                                "bodyBase64",
                                Base64.encodeToString(bytes, Base64.NO_WRAP),
                            ),
                    )
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun isStrippedFetchHeader(name: String): Boolean {
        val lower = name.lowercase()
        return lower in listOf(
            "authorization", "cookie", "host", "content-length",
            "connection", "proxy-authorization", "proxy-connection",
            "te", "trailer", "transfer-encoding", "upgrade", "origin",
            "referer",
        ) || lower.startsWith("sec-fetch-") || lower.startsWith("sec-ch-")
    }

    private fun validatePublicUrl(urlText: String): URL {
        val url = try {
            URL(urlText)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid URL: $urlText")
        }
        val protocol = url.protocol.lowercase()
        if (protocol != "http" && protocol != "https") {
            throw IllegalArgumentException(
                "Only http/https fetch is supported")
        }
        val host = url.host?.lowercase().orEmpty()
        if (host.isEmpty() || host == "localhost" ||
            host.endsWith(".localhost") || host.endsWith(".local") ||
            host.endsWith(".internal") || host.endsWith(".home.arpa") ||
            host == ExtensionFiles.HOST
        ) {
            throw IllegalArgumentException(
                "Fetch to local/private hosts is blocked")
        }
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (_: Exception) {
            throw IllegalStateException("Could not resolve host: $host")
        }
        if (addresses.isEmpty() ||
            addresses.any { !isPublicAddress(it) }
        ) {
            throw IllegalArgumentException(
                "Fetch to local/private hosts is blocked")
        }
        // Strip any embedded credentials; never send them.
        if (url.userInfo != null) {
            val portPart = if (url.port >= 0) ":${url.port}" else ""
            return URL(
                "${url.protocol}://${url.host}$portPart${url.file}")
        }
        return url
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress ||
            address.isAnyLocalAddress
        ) {
            return false
        }
        val bytes = address.address
        return when (address) {
            is Inet4Address -> {
                val a = bytes[0].toInt() and 0xFF
                val b = bytes[1].toInt() and 0xFF
                val c = bytes[2].toInt() and 0xFF
                when {
                    a == 0 || a == 10 || a == 127 -> false
                    a == 100 && b in 64..127 -> false // CGNAT
                    a == 169 && b == 254 -> false
                    a == 172 && b in 16..31 -> false
                    a == 192 && b == 0 && c == 0 -> false
                    a == 192 && b == 0 && c == 2 -> false // TEST-NET-1
                    a == 192 && b == 88 && c == 99 -> false
                    a == 192 && b == 168 -> false
                    a == 198 && b in 18..19 -> false // benchmarking
                    a == 198 && b == 51 && c == 100 -> false // TEST-NET-2
                    a == 203 && b == 0 && c == 113 -> false // TEST-NET-3
                    a >= 224 -> false // multicast + reserved
                    else -> true
                }
            }
            is Inet6Address -> {
                val first = bytes[0].toInt() and 0xFF
                val second = bytes[1].toInt() and 0xFF
                when {
                    // fe80::/10 link-local, fc00::/7 unique-local,
                    // ff00::/8 multicast, 2001:db8::/32 documentation
                    first == 0xFE && (second and 0xC0) == 0x80 -> false
                    (first and 0xFE) == 0xFC -> false
                    first == 0xFF -> false
                    first == 0x20 && second == 0x01 &&
                        (bytes[2].toInt() and 0xFF) == 0x0D &&
                        (bytes[3].toInt() and 0xFF) == 0xB8 -> false
                    else -> true
                }
            }
            else -> false
        }
    }
}
