package com.hendra.musemultiapp

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class AccountWebActivity : AppCompatActivity() {

    private lateinit var backBtn: Button
    private lateinit var extensionsBtn: Button
    private lateinit var refreshBtn: Button
    private lateinit var closePopupBtn: Button
    private lateinit var mainWebContainer: FrameLayout
    private lateinit var loadingView: ProgressBar
    private lateinit var popupOverlayRoot: LinearLayout
    private lateinit var popupDomainLabel: TextView
    private lateinit var popupWebContainer: FrameLayout
    private lateinit var downloadBannerRoot: LinearLayout
    private lateinit var downloadBannerText: TextView
    private lateinit var downloadOpenBtn: Button
    private lateinit var downloadDirBtn: Button
    private lateinit var connectorRetryBtn: Button
    private lateinit var connectorCheckBtn: Button
    private lateinit var connectorDiagBtn: Button
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var currentSpec: AndroidAccountSessionSpec? = null
    private var mainWebView: WebView? = null
    private var committedAuthority: String? = null
    private var popupWebView: WebView? = null
    // True once the popup has entered an auth/connect flow (allowed host,
    // OAuth host or OAuth-looking URL). From then on its redirect chain may
    // pass through unknown intermediate hosts and stays in-app; a popup whose
    // first real navigation is a plain external link is handed to the system
    // browser instead.
    private var popupAuthFlow: Boolean = false
    // Whether the popup came from a user gesture. Async Connect popups have
    // no gesture and are allowed for auth URLs, but a gesture-less popup to
    // a plain external site is dropped instead of auto-opening the browser.
    private var popupUserGesture: Boolean = false
    // External connect/OAuth handed to the phone browser / Custom Tab.
    // While set, returning to this activity (onResume after onPause, or a
    // deep-link callback) verifies the connector's real status on this
    // account (scheduled refresh+probe, see checkExternalAuthReturn).
    // Persisted via AccountSessionCoordinator so process death in the
    // browser still verifies on the next open of the same account.
    private var pendingExternalAuth: AccountSessionCoordinator.PendingExternalAuth? = null
    private var externalAuthLeftApp: Boolean = false
    // Same-account confirmation shown before a connector connect flow is
    // handed to the phone browser / native app (see openExternalAuthTab).
    private var externalAuthDialog: AlertDialog? = null
    // Email of the Muse account signed in inside this WebView, learned
    // from the identity probe; named in the confirmation dialog and in
    // the honest not-connected banner so the user can match it in the
    // phone browser. Never read from the phone browser itself.
    private var lastKnownAccountEmail: String? = null
    // Email is only trusted for the account uuid it was probed from
    // (API/data-email evidence, never chat body text); reset on every
    // account switch so the same-account dialog can never name
    // another account's email.
    private var lastKnownAccountEmailUuid: String? = null
    private var lastKnownAccountEmailSource: String = ""
    // Connect-intent capture: a Connect/Hubungkan tap on a connector
    // card (document-start click capture) or an observed POST to a
    // connect endpoint arms external routing for 30s, so async
    // window.open OAuth with an expired gesture token still leaves
    // the WebView with the same-account dialog.
    private var connectIntentAtMs: Long = 0L
    private var connectIntentLabel: String = ""
    private var connectIntentSource: String = ""
    private var connectIntentSpecUuid: String = ""
    private var connectIntentSlug: String = ""
    private var lastExternalAuthLaunchAtMs: Long = 0L
    private var connectIntentWatchdog: Runnable? = null
    // Per-attempt connector diagnostics (no credentials/query/token).
    private val connectorDiagnostics = mutableListOf<String>()
    private var connectorDiagSpecUuid: String = ""
    // Banner ownership: a sticky connector verdict is not overwritten
    // by a download status.
    private var bannerKind: String = ""
    // Scheduled post-return connector-status verification (0/3/8/15s).
    private val connectorVerifyRunnables = mutableListOf<Runnable>()
    private var connectorVerifySeq: Long = 0L
    private var lastConnectorSlug: String = ""
    private var lastConnectorLabel: String = ""
    private var lastConnectorReturnUrl: String = ""
    private var lastConnectorVerifyState: String = ""
    private var lastConnectorSpecUuid: String = ""
    // Last user-gesture navigation in the main frame, to recognise a
    // server redirect chain that leaves for an OAuth host right after a
    // Connect tap whose first leg was not itself recognisable.
    private var lastMainGestureAtMs: Long = 0L
    private var lastMainGestureOnAllowedHost: Boolean = false
    private var mainInputEnabled: Boolean = false
    private var popupInputEnabled: Boolean = false
    private var closingFromManager: Boolean = false
    private var capturedIdentityHint: String? = null
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingWebPermissionAllowedResources: Array<String>? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var identityProbeRunnable: Runnable? = null
    private var probeAwaitingConfirm: Boolean = false
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val probeExecutor = Executors.newCachedThreadPool()
    private val activeSessionGeneration = AtomicLong(1L)
    private val blobLock = Any()
    private val pendingBlobTokens = HashMap<String, BlobInitMeta>()
    private val activeBlobSessions = HashMap<String, BlobTransferSession>()
    private val blobBridge = AndroidBlobDownloadBridge()
    private val desktopBridge = AndroidDesktopBridge()
    // Puzzle panel (extension list + popup/options) for the account
    // toolbar. Data comes from Rust in the session spec (same storage as
    // the manager UI); toggles round-trip through Rust, which rebuilds
    // the content-script runtime and pushes it back via applyExtensionUpdate.
    private val extensionPanel: ExtensionPanelController by lazy {
        ExtensionPanelController(this, object : ExtensionPanelController.Host {
            override fun currentSpec(): AndroidAccountSessionSpec? = this@AccountWebActivity.currentSpec

            override fun accountTabInfoJson(): String =
                this@AccountWebActivity.accountTabInfoJson()

            override fun evalInAccountPage(script: String, callback: (String?) -> Unit) {
                uiHandler.post {
                    val main = mainWebView
                    if (main == null) {
                        callback(null)
                    } else {
                        main.evaluateJavascript(script) { result -> callback(result) }
                    }
                }
            }

            override fun openExternalUrl(url: String) {
                openExternalBrowser(Uri.parse(url))
            }

            override fun onExtensionToggle(ext: PanelExtension, enabled: Boolean) {
                handleExtensionToggle(ext, enabled)
            }
        })
    }
    private fun accountTabInfoJson(): String {
        val main = mainWebView
        return JSONObject().apply {
            put("id", 1)
            put("windowId", 1)
            put("index", 0)
            put("active", true)
            put("highlighted", true)
            put("currentWindow", true)
            put("url", main?.url ?: currentSpec?.entryUrl ?: "")
            put("title", main?.title ?: "")
            put("status", "complete")
            put("incognito", false)
        }.toString()
    }

    // Broker host actions for background/content-originated requests.
    private val extensionHostActions = object : ExtensionHostActions {
        override fun tabInfoJson(): String = accountTabInfoJson()

        override fun evalInAccountPage(
            script: String,
            callback: (String?) -> Unit,
        ) {
            uiHandler.post {
                val main = mainWebView
                if (main == null) callback(null)
                else main.evaluateJavascript(script) { callback(it) }
            }
        }

        override fun openExternalUrl(url: String) {
            uiHandler.post { openExternalBrowser(Uri.parse(url)) }
        }

        override fun openOptionsPage(extId: String) {
            uiHandler.post { extensionPanel.openOptionsPageFor(extId) }
        }

        override fun openExtensionPage(
            extId: String,
            path: String,
            isOptions: Boolean,
        ) {
            uiHandler.post {
                extensionPanel.openExtensionPageFor(extId, path, isOptions)
            }
        }

        override fun closePopup() {
            uiHandler.post { extensionPanel.dismissPage() }
        }

        override fun reportContentHeight(cssPx: Int) {
            uiHandler.post { extensionPanel.onPopupContentHeight(cssPx) }
        }

        override fun reloadPopup() {
            uiHandler.post { extensionPanel.reloadPopupPage() }
        }

        override fun showNotification(title: String, message: String) {
            uiHandler.post {
                Toast.makeText(
                    this@AccountWebActivity,
                    if (message.isEmpty()) title else "$title\n$message",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private inner class ConnectIntentBridge {
        @JavascriptInterface
        fun record(label: String) {
            recordEvent(
                JSONObject()
                    .put("source", "click")
                    .put("label", label)
                    .toString())
        }

        @JavascriptInterface
        fun recordEvent(json: String) {
            val spec = currentSpec ?: return
            val obj = try {
                JSONObject(json)
            } catch (_: Exception) {
                return
            }
            val source = obj.optString("source").ifEmpty { "click" }
            val label = obj.optString("label").take(120)
            val slug = obj.optString("slug").lowercase()
                .filter { it.isLetterOrDigit() || it == '-' }
            val url = obj.optString("url")
            val now = System.currentTimeMillis()
            connectIntentAtMs = now
            connectIntentLabel = label
            connectIntentSource = source
            connectIntentSpecUuid = spec.uuid
            if (slug.isNotEmpty()) connectIntentSlug = slug
            val uri = url.takeIf { it.isNotEmpty() }
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
            diag(
                "detect source=$source slug=${slug.ifEmpty { "?" }} " +
                    "label=" + label.take(60)
                        .replace(Regex("[^A-Za-z0-9 _-]"), "") +
                    (uri?.let {
                        " host=" + (it.host ?: "") + " path=" +
                            pathTemplate(it.path.orEmpty())
                    } ?: "") +
                    " t+0ms")
            if (source == "spa" && uri != null &&
                AccountSessionCoordinator.isExternalAuthUrl(uri)
            ) {
                uiHandler.post {
                    if (currentSpec === spec &&
                        externalAuthDialog?.isShowing != true
                    ) {
                        openExternalAuthTab(spec, uri, isPopup = false)
                    }
                }
            }
            if (source == "dom-card" || source == "click") {
                scheduleConnectIntentWatchdog(spec, now)
            }
        }
    }

    /**
     * A Connect click was detected but no navigation/dialog/launch
     * followed within a short window: say so in diagnostics and
     * offer the manual path instead of staying silent.
     */
    private fun scheduleConnectIntentWatchdog(
        spec: AndroidAccountSessionSpec,
        intentAtMs: Long,
    ) {
        connectIntentWatchdog?.let { uiHandler.removeCallbacks(it) }
        val runnable = Runnable {
            if (currentSpec !== spec || isFinishing || isDestroyed) {
                return@Runnable
            }
            if (connectIntentAtMs != intentAtMs) return@Runnable
            if (externalAuthDialog?.isShowing == true) return@Runnable
            if (lastExternalAuthLaunchAtMs >= intentAtMs) return@Runnable
            if (pendingExternalAuth?.uuid == spec.uuid &&
                (pendingExternalAuth?.launchedAtMs ?: 0L) >= intentAtMs
            ) {
                return@Runnable
            }
            if (popupWebView != null) return@Runnable
            val slug = connectIntentSlug
            diag(
                "klik terdeteksi, navigasi tidak terlihat " +
                    "slug=${slug.ifEmpty { "?" }} t+" +
                    "${System.currentTimeMillis() - intentAtMs}ms")
            if (slug.isNotEmpty()) {
                val label = AccountSessionCoordinator
                    .connectorLabelFor(slug)
                showConnectorStatus(
                    AccountSessionLanguage.textIdEn(
                        "Klik Connect $label terdeteksi, tapi halaman tidak membuka connect. Buka jalur manual sekarang?",
                        "Connect $label click detected, but the page did not open the connect flow. Open the manual path now?",
                    ),
                    isError = true, showRetry = true, autoHide = false,
                )
                lastConnectorSlug = slug
                lastConnectorLabel = label
                lastConnectorReturnUrl = mainWebView?.url ?: spec.entryUrl
                lastConnectorVerifyState = "manual"
                lastConnectorSpecUuid = spec.uuid
                // Same-account dialog with Browser HP / in-app /
                // copy-link choices for the known connect URL.
                openExternalAuthTab(
                    spec,
                    Uri.parse(
                        "https://agent.meta.ai/connectors/connect/$slug"),
                    isPopup = false,
                )
            } else {
                showConnectorStatus(
                    AccountSessionLanguage.textIdEn(
                        "Klik Connect terdeteksi, tapi navigasi tidak terlihat dan connector tidak dikenali. Buka halaman Connectors lalu tap Connect lagi, atau lihat Detail diagnostik.",
                        "Connect click detected, but no navigation was seen and the connector was not recognised. Open the Connectors page and tap Connect again, or see diagnostic details.",
                    ),
                    isError = true, showRetry = true, autoHide = false,
                )
                lastConnectorSlug = ""
                lastConnectorLabel = ""
                lastConnectorReturnUrl = mainWebView?.url ?: spec.entryUrl
                lastConnectorVerifyState = "manual"
                lastConnectorSpecUuid = spec.uuid
            }
        }
        connectIntentWatchdog = runnable
        uiHandler.postDelayed(runnable, 6_000L)
    }

    private val connectIntentBridge = ConnectIntentBridge()

    private fun connectIntentArmed(spec: AndroidAccountSessionSpec): Boolean =
        connectIntentSpecUuid == spec.uuid &&
            System.currentTimeMillis() - connectIntentAtMs in 0..30_000L

    private fun observeConnectRequest(request: WebResourceRequest) {
        // Observation only: never block or rewrite the request.
        try {
            if (!request.method.equals("POST", ignoreCase = true)) return
            val uri = request.url ?: return
            val path = uri.path?.lowercase().orEmpty()
            val spec = currentSpec ?: return
            val connectPath = path.contains("/connectors/connect") ||
                path.contains("/vault/connect") ||
                (path.contains("/connector") && path.contains("/connect"))
            if (!connectPath) return
            if (!AccountSessionCoordinator.hostMatchesAllowed(
                    uri, spec.allowedHosts) &&
                !AccountSessionCoordinator.isConnectorConnectUrl(uri)
            ) {
                return
            }
            connectIntentAtMs = System.currentTimeMillis()
            connectIntentLabel =
                AccountSessionCoordinator.connectorSlugFor(uri)
            connectIntentSource = "post"
            connectIntentSpecUuid = spec.uuid
            val postSlug = AccountSessionCoordinator.connectorSlugFor(uri)
            if (postSlug.isNotEmpty()) connectIntentSlug = postSlug
            diag(
                "connect-intent source=post host=" + (uri.host ?: "") +
                    " path=" + pathTemplate(path))
        } catch (_: Throwable) {
            // Diagnostics/intent must never break page traffic.
        }
    }

    /** Path with ids templated out; never query or tokens. */
    private fun pathTemplate(path: String): String =
        path.split('/').joinToString("/") { segment ->
            when {
                segment.isEmpty() -> segment
                segment.length > 24 -> "{id}"
                segment.all { it.isDigit() } -> "{id}"
                else -> segment
            }
        }.take(120)

    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "(unknown)"
        return email.first() + "***" + email.substring(at)
    }

    private fun diag(line: String) {
        val spec = currentSpec ?: return
        if (connectorDiagSpecUuid != spec.uuid) {
            connectorDiagSpecUuid = spec.uuid
            connectorDiagnostics.clear()
        }
        val stamp = java.text.SimpleDateFormat(
            "HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        connectorDiagnostics.add("$stamp $line")
        while (connectorDiagnostics.size > 60) {
            connectorDiagnostics.removeAt(0)
        }
        AccountSessionCoordinator.saveConnectorDiagnostics(
            applicationContext, spec.uuid,
            connectorDiagnostics.joinToString("\n"))
    }

    private fun connectorDiagnosticsText(): String {
        val spec = currentSpec
        if (connectorDiagnostics.isNotEmpty() &&
            connectorDiagSpecUuid == spec?.uuid
        ) {
            return connectorDiagnostics.joinToString("\n")
        }
        return spec?.let {
            AccountSessionCoordinator.loadConnectorDiagnostics(
                applicationContext, it.uuid)
        }.orEmpty().ifEmpty {
            AccountSessionLanguage.textIdEn(
                "Belum ada diagnostik untuk akun ini.",
                "No diagnostics for this account yet.")
        }
    }

    private fun showConnectorDiagnostics() {
        if (isFinishing || isDestroyed) return
        val text = connectorDiagnosticsText()
        AlertDialog.Builder(this)
            .setTitle(AccountSessionLanguage.textIdEn(
                "Detail diagnostik", "Diagnostic details"))
            .setMessage(text)
            .setPositiveButton(AccountSessionLanguage.textIdEn(
                "Salin", "Copy")) { _, _ ->
                val clipboard = getSystemService(
                    android.content.Context.CLIPBOARD_SERVICE)
                    as? android.content.ClipboardManager
                clipboard?.setPrimaryClip(
                    android.content.ClipData.newPlainText(
                        "connector-diagnostics", text))
                Toast.makeText(
                    this,
                    AccountSessionLanguage.textIdEn(
                        "Diagnostik disalin", "Diagnostics copied"),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton(AccountSessionLanguage.textIdEn(
                "Tutup", "Close"), null)
            .show()
    }

    // Current content-script runtime for the main account page. Kept
    // separate from the immutable spec (whose identity other callbacks
    // compare against) so a panel toggle can replace it in place.
    private var currentExtensionScript: String? = null
    private var extensionToggleTimeout: Runnable? = null
    private var downloadBannerHideRunnable: Runnable? = null
    private var lastDownloadedUri: Uri? = null
    private var lastDownloadedMime: String = "*/*"
    private var lastDownloadedFallbackDir: File? = null

    private data class BlobInitMeta(
        val generation: Long,
        val defaultName: String,
        val fallbackMime: String,
    )

    private data class BlobTransferSession(
        val token: String,
        val generation: Long,
        val defaultName: String,
        val tempFile: File,
        val stream: FileOutputStream,
        var mimeType: String,
        var hintName: String,
        var totalBytes: Long = 0L,
    )

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFilePathCallback ?: return@registerForActivityResult
        pendingFilePathCallback = null
        if (result.resultCode != RESULT_OK) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data
        val clip = data?.clipData
        val uris = if (clip != null && clip.itemCount > 0) {
            Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
        } else {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
        }
        callback.onReceiveValue(uris)
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val req = pendingWebPermissionRequest ?: return@registerForActivityResult
        val targetResources = pendingWebPermissionAllowedResources ?: emptyArray()
        pendingWebPermissionRequest = null
        pendingWebPermissionAllowedResources = null
        val granted = targetResources.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> true
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                else -> false
            }
        }.toTypedArray()
        if (granted.isNotEmpty()) {
            runCatching { req.grant(granted) }.onFailure { runCatching { req.deny() } }
        } else {
            runCatching { req.deny() }
        }
    }

    companion object {
        private var proxyOwner: java.lang.ref.WeakReference<AccountWebActivity>? = null

        // Document-start handler for the browser-extension runtime, per
        // WebView. Parked account pages are reused across sessions, so the
        // previous session's handler must be removed and replaced with the
        // current spec's script; otherwise a newly installed/updated/
        // disabled extension would keep running (or not running) with the
        // stale script captured when the view was first created.
        private val extensionScriptHandlers =
            java.util.Collections.synchronizedMap(
                java.util.WeakHashMap<WebView, ScriptHandler>()
            )

        private const val QUOTA_HOOK_INIT_SCRIPT = """
            (() => {
              try {
                if (location.protocol !== 'https:') return;
                if (window !== window.top) return;
                if (window.__maamNetHooked) return;
                window.__maamNetHooked = true;
                const initHost = (location.hostname || '').toLowerCase();
                const isPrimaryHost = initHost === 'muse.ai' || initHost.endsWith('.muse.ai') || initHost === 'app.hark.com' || initHost.endsWith('.hark.com') || initHost === 'cue.im' || initHost.endsWith('.cue.im') || initHost === 'manus.im' || initHost.endsWith('.manus.im') || initHost === 'doubao.com' || initHost.endsWith('.doubao.com');
                const setQuota = (text, pct) => {
                  if (!text) return;
                  const cleanPct = typeof pct === 'number' && Number.isFinite(pct)
                    ? Math.max(0, Math.min(100, Math.round(pct)))
                    : null;
                  const obj = { text: String(text).slice(0, 48), pct: cleanPct };
                  window.__maamQuota = obj;
                  try { localStorage.setItem('__maam_cached_quota__', JSON.stringify(obj)); } catch (_) {}
                };
                const saveDetail = (detail) => {
                  if (!detail || !detail.planLabel) return;
                  window.__maamQuotaDetail = detail;
                  try { localStorage.setItem('__maam_cached_quota_detail_v2__', JSON.stringify(detail)); } catch (_) {}
                  const rem = typeof detail.planUsedPercent === 'number'
                    ? Math.max(0, Math.min(100, 100 - detail.planUsedPercent))
                    : null;
                  setQuota(detail.planValue || detail.planLabel, rem);
                };
                const formatHarkReset = (iso) => {
                  if (!iso || typeof iso !== 'string') return null;
                  const d = new Date(iso);
                  if (Number.isNaN(d.getTime())) return null;
                  const pad = (n) => String(n).padStart(2, '0');
                  const hhmm = pad(d.getHours()) + ':' + pad(d.getMinutes());
                  const now = new Date();
                  const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
                  const targetStart = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
                  const diffDays = Math.round((targetStart - todayStart) / 86400000);
                  if (diffDays === 0) return '今天 ' + hhmm + ' 重置';
                  if (diffDays === 1) return '明天 ' + hhmm + ' 重置';
                  if (d.getFullYear() === now.getFullYear()) {
                    return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hhmm + ' 重置';
                  }
                  return d.getFullYear() + '年' + (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hhmm + ' 重置';
                };
                const mapHarkSub = (node) => {
                  if (!(location.hostname || '').toLowerCase().endsWith('hark.com')) return null;
                  if (!node || typeof node !== 'object') return null;
                  const meters = (node.meters && typeof node.meters === 'object' ? (node.meters.harkTokens || node.meters) : null)
                    || (node.harkTokens && typeof node.harkTokens === 'object' ? node.harkTokens : null)
                    || (('dailyLimit' in node || 'poolLimit' in node) ? node : null);
                  if (meters && typeof meters === 'object' && (typeof meters.dailyLimit === 'number' || typeof meters.poolLimit === 'number')) {
                    const rawPlan = (node.plan && typeof node.plan === 'object' && typeof node.plan.name === 'string' && node.plan.name.trim())
                      || (typeof node.planName === 'string' && node.planName.trim())
                      || (typeof node.plan === 'string' && node.plan.trim())
                      || '';
                    const shortPlan = rawPlan.replace(/^hark\s+/i, '').trim();
                    const hasDaily = typeof meters.dailyLimit === 'number' && meters.dailyLimit > 0 && typeof meters.dailyUsed === 'number';
                    const hasMonthly = typeof meters.poolLimit === 'number' && meters.poolLimit > 0 && typeof meters.poolUsed === 'number';
                    if (hasDaily || hasMonthly) {
                      const dailyPct = hasDaily ? Math.max(0, Math.min(100, Math.round((meters.dailyUsed / meters.dailyLimit) * 100))) : null;
                      const monthlyPct = hasMonthly ? Math.max(0, Math.min(100, Math.round((meters.poolUsed / meters.poolLimit) * 100))) : null;
                      if (hasDaily) {
                        return {
                          planLabel: shortPlan ? (shortPlan + ' · 每日') : '每日上限',
                          planValue: '已使用 ' + dailyPct + '%',
                          planSubtext: formatHarkReset(meters.dailyResetsAt),
                          planUsedPercent: dailyPct,
                          extraLabel: hasMonthly ? '每月上限' : null,
                          extraValue: hasMonthly ? ('已使用 ' + monthlyPct + '%') : null,
                          extraSubtext: hasMonthly ? formatHarkReset(meters.poolResetsAt) : null,
                          extraUsedPercent: monthlyPct
                        };
                      }
                      return {
                        planLabel: shortPlan ? (shortPlan + ' · 每月') : '每月上限',
                        planValue: '已使用 ' + monthlyPct + '%',
                        planSubtext: formatHarkReset(meters.poolResetsAt),
                        planUsedPercent: monthlyPct,
                        extraLabel: null,
                        extraValue: null,
                        extraSubtext: null,
                        extraUsedPercent: null
                      };
                    }
                  }
                  const u = node.usage || node.billing || node.credits || node.subscription || node;
                  if (!u || typeof u !== 'object' || 'page' in u || 'items' in u || 'messages' in u) return null;
                  const rem = u.remaining ?? u.remaining_credits ?? u.remainingCredits ?? u.credits_remaining ?? u.creditsRemaining ?? u.balance ?? u.creditBalance ?? u.left;
                  const tot = u.total ?? u.limit ?? u.total_credits ?? u.totalCredits ?? u.max ?? u.allowance;
                  const used = u.used ?? u.used_credits ?? u.usedCredits ?? u.consumed;
                  const planName = u.plan_name || u.planName || u.plan || node.plan_name || node.planName || node.plan || (typeof node.tier === 'string' ? node.tier : null) || (typeof u.name === 'string' ? u.name : null) || 'Hark 额度';
                  if (typeof rem === 'number' || typeof used === 'number') {
                    let usedPct = null;
                    let planVal = '';
                    if (typeof tot === 'number' && tot > 0) {
                      const actualUsed = typeof used === 'number' ? used : (tot - (typeof rem === 'number' ? rem : 0));
                      usedPct = Math.max(0, Math.min(100, Math.round((actualUsed / tot) * 100)));
                      planVal = '已使用 ' + usedPct + '%';
                    } else if (typeof rem === 'number') {
                      planVal = '剩余 ' + rem;
                    }
                    const resetsAt = u.resets_at ?? u.resetsAt;
                    return {
                      planLabel: String(planName),
                      planValue: planVal,
                      planSubtext: resetsAt ? ('将在 ' + new Date(resetsAt).toLocaleDateString() + ' 重置') : (u.period ? ('周期: ' + u.period) : null),
                      planUsedPercent: usedPct,
                      extraLabel: null,
                      extraValue: null,
                      extraSubtext: null,
                      extraUsedPercent: null
                    };
                  }
                  return null;
                };
                const mapSub = (node) => {
                  if (!node || typeof node !== 'object') return null;
                  const harkRes = mapHarkSub(node);
                  if (harkRes) return harkRes;
                  const s = (node.subscription && typeof node.subscription === 'object' && node.subscription.usage)
                    ? node.subscription
                    : node;
                  const u = s.usage;
                  if (!u || typeof u !== 'object') return null;
                  if (!('state' in u) && !('percentUsed' in u) && !('percent_used' in u) && !('quotaStatus' in u) && !('quota_status' in u)) {
                    return null;
                  }
                  const subType = s.subscriptionType || s.subscription_type || '';
                  const tierName = (s.tier && typeof s.tier.name === 'string' && s.tier.name.trim()) || '';
                  const planLabel = (typeof s.usageRowLabel === 'string' && s.usageRowLabel.trim())
                    || (typeof s.usage_row_label === 'string' && s.usage_row_label.trim())
                    || tierName
                    || (subType === 'PAID' ? '订阅版' : subType === 'COMPLIMENTARY' ? '赠送版' : subType === 'FREE' ? '免费版' : '基础额度');
                  const rawPct = typeof u.percentUsed === 'number' ? u.percentUsed : u.percent_used;
                  const qStatus = u.quotaStatus || u.quota_status || '';
                  let planUsedPercent = null;
                  if (u.state !== 'UNLIMITED' && typeof rawPct === 'number' && Number.isFinite(rawPct)) {
                    planUsedPercent = Math.max(0, Math.min(100, Math.round(rawPct)));
                  } else if (qStatus === 'DEPLETED') {
                    planUsedPercent = 100;
                  }
                  const rawVal = (typeof s.usageRowValueLabel === 'string' && s.usageRowValueLabel.trim())
                    || (typeof s.usage_row_value_label === 'string' && s.usage_row_value_label.trim())
                    || '';
                  const planValue = rawVal
                    || (u.state === 'UNLIMITED' ? '无限额度'
                      : planUsedPercent !== null ? ('已使用 ' + planUsedPercent + '%')
                      : qStatus === 'DEPLETED' ? '已用尽'
                      : qStatus === 'LOW' ? '额度偏低'
                      : '额度充足');
                  let planSubtext = (typeof s.statusSubtitle === 'string' && s.statusSubtitle.trim())
                    || (typeof s.status_subtitle === 'string' && s.status_subtitle.trim())
                    || (typeof s.usageRowFooter === 'string' && s.usageRowFooter.trim())
                    || (typeof s.usage_row_footer === 'string' && s.usage_row_footer.trim())
                    || null;
                  if (!planSubtext) {
                    const rawReset = u.resetsAt ?? u.resets_at;
                    if (typeof rawReset === 'number' && rawReset > 1000000000) {
                      const ms = rawReset > 100000000000 ? rawReset : rawReset * 1000;
                      const d = new Date(ms);
                      if (!Number.isNaN(d.getTime())) {
                        planSubtext = '将在 ' + (d.getMonth() + 1) + '月' + d.getDate() + '日重置';
                      }
                    }
                  }
                  const topupVal = (typeof s.topupRowValueLabel === 'string' && s.topupRowValueLabel.trim())
                    || (typeof s.topup_row_value_label === 'string' && s.topup_row_value_label.trim())
                    || '';
                  const topupBal = typeof s.topupBalance === 'number' ? s.topupBalance : s.topup_balance;
                  const topupTot = typeof s.topupTotal === 'number' ? s.topupTotal : s.topup_total;
                  let extraLabel = null;
                  let extraValue = null;
                  let extraSubtext = null;
                  let extraUsedPercent = null;
                  if (topupVal || (typeof topupTot === 'number' && topupTot > 0)) {
                    extraLabel = (typeof s.topupRowLabel === 'string' && s.topupRowLabel.trim())
                      || (typeof s.topup_row_label === 'string' && s.topup_row_label.trim())
                      || '额外的使用额度';
                    if (typeof topupTot === 'number' && topupTot > 0 && typeof topupBal === 'number') {
                      extraUsedPercent = Math.max(0, Math.min(100, Math.round(((topupTot - topupBal) / topupTot) * 100)));
                    }
                    extraValue = topupVal || (extraUsedPercent !== null ? ('已使用 ' + extraUsedPercent + '%') : null);
                    extraSubtext = '从不过期';
                  }
                  return {
                    planLabel,
                    planValue,
                    planSubtext,
                    planUsedPercent,
                    extraLabel,
                    extraValue,
                    extraSubtext,
                    extraUsedPercent
                  };
                };
                window.__maamMapSub = mapSub;
                window.__maamSaveDetail = saveDetail;
                window.__maamRefreshHarkQuota = async (force) => {
                  if (window.__maamQuotaInflight) return;
                  const now = Date.now();
                  if (!force && window.__maamQuotaFetchedAt && now - window.__maamQuotaFetchedAt < 90000) return;
                  const curHost = (location.hostname || '').toLowerCase();
                  if (curHost !== 'app.hark.com' && !curHost.endsWith('.hark.com')) return;
                  window.__maamQuotaInflight = true;
                  try {
                    const fetchFn = window.__maamOrigFetch || window.fetch;
                    const res = await fetchFn.call(window, '/api/billing/summary', {
                      credentials: 'include',
                      headers: { Accept: 'application/json' }
                    });
                    if (res && res.ok) {
                      const data = await res.json();
                      const mapped = mapHarkSub(data);
                      if (mapped) {
                        window.__maamQuotaFetchedAt = Date.now();
                        saveDetail(mapped);
                      }
                    }
                    if (!window.__maamApiEmail) {
                      try {
                        const profRes = await fetchFn.call(window, '/api/profile', {
                          credentials: 'include',
                          headers: { Accept: 'application/json' }
                        });
                        if (profRes && profRes.ok) {
                          const prof = await profRes.json();
                          if (prof && typeof prof.email === 'string' && prof.email.includes('@')) {
                            window.__maamApiEmail = prof.email.trim().toLowerCase();
                          }
                        }
                      } catch (_) {}
                    }
                  } catch (_) {
                  } finally {
                    window.__maamQuotaInflight = false;
                  }
                };
                const inspectNode = (node, depth, skipSub) => {
                  if (!node || typeof node !== 'object' || depth > 6) return;
                  if (Array.isArray(node)) {
                    for (let i = 0; i < node.length && i < 15; i++) inspectNode(node[i], depth + 1, skipSub);
                    return;
                  }
                  if (typeof node.email === 'string' && /^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(node.email.trim())) {
                    window.__maamApiEmail = node.email.trim().toLowerCase();
                  }
                  let nextSkipSub = Boolean(skipSub);
                  if (!nextSkipSub) {
                    const mapped = mapSub(node);
                    if (mapped) {
                      saveDetail(mapped);
                      nextSkipSub = true;
                    }
                  }
                  const remCredits = node.remaining_credits ?? node.credits_remaining ?? node.credit_balance ?? node.quota_remaining;
                  if (typeof remCredits === 'number' && Number.isFinite(remCredits)) {
                    const total = node.total_credits ?? node.monthly_limit ?? node.quota_limit;
                    if (typeof total === 'number' && total > 0) {
                      const pct = Math.max(0, Math.min(100, Math.round((remCredits / total) * 100)));
                      setQuota('剩余 ' + remCredits + '/' + total, pct);
                    } else {
                      setQuota('剩余额度 ' + remCredits, null);
                    }
                  }
                  if (node.code === 'out_of_credits' || node.error === 'rate_limit_exceeded') {
                    setQuota('额度已用尽', 0);
                  }
                  const keys = Object.keys(node);
                  for (let i = 0; i < keys.length && i < 24; i++) {
                    const v = node[keys[i]];
                    if (v && typeof v === 'object') inspectNode(v, depth + 1, nextSkipSub);
                  }
                };
                const inspectText = (txt) => {
                  if (typeof txt !== 'string' || txt.length < 2 || txt.length > 600000) return;
                  if (!/percent_used|percentUsed|quota_status|quotaStatus|usage_row_value_label|usageRowValueLabel|topup_balance|topupBalance|remaining_credits|credit_balance|out_of_credits|UNLIMITED|email|credits|allowance|balance|usage|tokens|billing|subscription|harkTokens|dailyLimit|dailyUsed|poolLimit|poolUsed|dailyResetsAt|poolResetsAt|meters/i.test(txt)) return;
                  try {
                    inspectNode(JSON.parse(txt), 0, false);
                    return;
                  } catch (_) {}
                  const lines = txt.split('\n');
                  for (let i = 0; i < lines.length && i < 80; i++) {
                    const idx = lines[i].indexOf(':');
                    if (idx > 0 && idx < 12) {
                      const rest = lines[i].slice(idx + 1).trim();
                      if (rest.startsWith('{') || rest.startsWith('[')) {
                        try { inspectNode(JSON.parse(rest), 0, false); } catch (_) {}
                      }
                    }
                  }
                };
                if (isPrimaryHost) {
                  const origFetch = window.fetch;
                  if (typeof origFetch === 'function') {
                    window.__maamOrigFetch = origFetch;
                    const UPLOAD_PATH_RE = /\/(?:fs\/|upload|files\/|attachments?\/|media\/|presign|blob)/i;
                    const isBinaryReqBody = (body) => {
                      if (!body) return false;
                      try {
                        if (typeof FormData !== 'undefined' && body instanceof FormData) return true;
                        if (typeof Blob !== 'undefined' && body instanceof Blob) return true;
                        if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) return true;
                        if (typeof ReadableStream !== 'undefined' && body instanceof ReadableStream) return true;
                      } catch (_) {}
                      return false;
                    };
                    window.fetch = function(...args) {
                      const reqUrl = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                      const reqInit = args[1];
                      const reqMethod = String((reqInit && reqInit.method) || (args[0] && args[0].method) || 'GET').toUpperCase();
                      const isUploadReq = reqMethod === 'PUT' || isBinaryReqBody(reqInit && reqInit.body);
                      const p = origFetch.apply(this, args);
                      p.then((res) => {
                        try {
                          let reqPath = '';
                          try {
                            const parsedUrl = new URL(reqUrl || '', location.origin);
                            if (parsedUrl.origin === location.origin || parsedUrl.hostname === 'api.manus.im') {
                              reqPath = parsedUrl.pathname;
                            }
                          } catch (_) {}
                          const ct = (res.headers && res.headers.get('content-type')) || '';
                          const contentLen = parseInt((res.headers && res.headers.get('content-length')) || '0', 10) || 0;
                          const skipBodyClone = !reqPath || isUploadReq || res.bodyUsed || contentLen > 1048576 || UPLOAD_PATH_RE.test(reqPath);
                          if (!skipBodyClone && !ct.includes('event-stream') && !ct.includes('ndjson') && !ct.includes('stream') && (ct.includes('json') || ct.includes('text'))) {
                            res.clone().text().then(inspectText).catch(() => {});
                          }
                          if (reqUrl.includes('/api/messages') && initHost.endsWith('hark.com')) {
                            clearTimeout(window.__maamPostHarkChatTimer);
                            window.__maamPostHarkChatTimer = setTimeout(() => {
                              if (typeof window.__maamRefreshHarkQuota === 'function') {
                                window.__maamRefreshHarkQuota(true);
                              }
                            }, 6000);
                          }
                        } catch (_) {}
                      }).catch(() => {});
                      return p;
                    };
                  }
                  const OrigWS = window.WebSocket;
                  const skipWsHook = ['muse.ai', 'metaaivm.com', 'ecto1usercontent.com', 'metaaiusercontent.com', 'hatch.ai', 'meta.ai', 'meta.com', 'hark.com', 'hark.ai', 'e2b.dev', 'e2b.app', 'daytona.io', 'browserbase.com', 'livekit.cloud', 'novnc.com'].some((d) => initHost === d || initHost.endsWith('.' + d));
                  if (!skipWsHook && typeof OrigWS === 'function') {
                    window.WebSocket = new Proxy(OrigWS, {
                      construct(target, args, newTarget) {
                        const ws = Reflect.construct(target, args, newTarget);
                        ws.addEventListener('message', (ev) => {
                          if (typeof ev.data === 'string') inspectText(ev.data);
                        });
                        return ws;
                      }
                    });
                  }
                }
              } catch (_) {}
            })();
        """

        private const val ANDROID_DOWNLOAD_BRIDGE_NAME = "__maamAndroidDownload"
        private const val MAX_BLOB_DOWNLOAD_BYTES = 256L * 1024L * 1024L
        private const val BLOB_DOWNLOAD_INIT_SCRIPT = """
            (() => {
              try {
                if (window !== window.top || window.__maamBlobDownloads) return;
                const objectUrls = new Map();
                const downloads = new Map();
                window.__maamBlobDownloads = downloads;
                const createObjectURL = URL.createObjectURL.bind(URL);
                const revokeObjectURL = URL.revokeObjectURL.bind(URL);
                URL.createObjectURL = (object) => {
                  const url = createObjectURL(object);
                  if (object instanceof Blob) objectUrls.set(url, object);
                  return url;
                };
                URL.revokeObjectURL = (url) => {
                  objectUrls.delete(String(url));
                  return revokeObjectURL(url);
                };
                const remember = (link) => {
                  const url = link?.href;
                  if (!url || !url.startsWith('blob:')) return;
                  const expiresAt = Date.now() + 15000;
                  downloads.set(url, { name: link.download, blob: objectUrls.get(url), expiresAt });
                  setTimeout(() => {
                    if (downloads.get(url)?.expiresAt === expiresAt) downloads.delete(url);
                  }, 15000);
                };
                const click = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function () {
                  remember(this);
                  return click.call(this);
                };
                document.addEventListener('click', (event) => {
                  const path = typeof event.composedPath === 'function' ? event.composedPath() : null;
                  let link = path ? path.find((el) => el instanceof HTMLAnchorElement && el.hasAttribute('href')) : null;
                  if (!link) link = event.target?.closest?.('a[href]');
                  if (link instanceof HTMLAnchorElement) remember(link);
                }, true);
              } catch (_) {}
            })();
        """

        private val DOWNLOAD_HINT_EXTENSIONS = setOf(
            "pdf", "zip", "rar", "7z", "tar", "gz", "tgz",
            "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "ico",
            "mp4", "mov", "webm", "mkv", "avi", "mp3", "wav", "m4a", "ogg", "flac",
            "csv", "tsv", "json", "txt", "md", "xml", "yaml", "yml",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "apk",
        )

        // Google (and others) reject OAuth from embedded WebViews with
        // disallowed_useragent when the UA carries the "; wv" WebView token
        // and the legacy "Version/x" token. Strip both so the UA reads as
        // mobile Chrome. This is best-effort only: Google can still detect a
        // WebView via client hints / X-Requested-With, which Android does not
        // let us remove; the officially supported Google path remains a
        // Custom Tab / system browser (see openAuthTab).
        private fun sanitizeAndroidUserAgent(raw: String): String {
            return raw
                .replace("; wv)", ")")
                .replace(";wv)", ")")
                .replace(" wv)", ")")
                .replace(Regex("""Version/\d+(?:\.\d+)*\s+"""), "")
                .replace(Regex("""\s{2,}"""), " ")
                .trim()
        }

        private fun parseContentDispositionFilename(header: String?): String? {
            if (header.isNullOrBlank()) return null
            val extMatch = Regex("""filename\*\s*=\s*(?:UTF-8|utf-8)''([^;\r\n]+)""").find(header)
            if (extMatch != null) {
                val decoded = runCatching {
                    URLDecoder.decode(extMatch.groupValues[1].trim().trim('"', '\''), "UTF-8")
                }.getOrNull()?.trim()
                if (!decoded.isNullOrEmpty()) return decoded
            }
            val plainMatch = Regex("""filename\s*=\s*(?:"([^"\r\n]+)"|([^;\r\n]+))""", RegexOption.IGNORE_CASE).find(header)
            val raw = plainMatch?.groupValues?.get(1)?.ifEmpty { plainMatch.groupValues[2] }?.trim()
            return raw?.trim('"', '\'')?.takeIf { it.isNotEmpty() }
        }

        private fun sanitizeDownloadFilename(rawName: String?, mimeType: String?): String {
            val cleaned = (rawName ?: "")
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("""[\r\n\t\u0000-\u001F]"""), "")
                .replace(Regex("""[:*?"<>|]"""), "_")
                .trim()
                .trimStart('.')
            val base = if (cleaned.isEmpty()) "download_${System.currentTimeMillis()}" else cleaned
            val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val hasExt = base.contains('.') && base.substringAfterLast('.').length in 1..8
            if (!hasExt && cleanMime.isNotEmpty() && cleanMime != "application/octet-stream") {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(cleanMime)
                if (!ext.isNullOrEmpty()) {
                    return "$base.$ext"
                }
            }
            return base
        }

        private fun resolveMimeType(filename: String, declaredMime: String?): String {
            val trimmed = declaredMime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (trimmed.isNotEmpty() && trimmed != "application/octet-stream") {
                return trimmed
            }
            val ext = filename.substringAfterLast('.', "").lowercase()
            if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            }
            return trimmed.ifEmpty { "application/octet-stream" }
        }

        private fun shouldInterceptUrlAsDownload(uri: Uri?, checkExtension: Boolean): Boolean {
            if (uri == null) return false
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme == "data") return true
            if (scheme != "https" && scheme != "http") return false
            val queryNames = runCatching { uri.queryParameterNames }.getOrDefault(emptySet())
            if (queryNames.any {
                    it.equals("response-content-disposition", ignoreCase = true) ||
                        it.equals("content-disposition", ignoreCase = true) ||
                        it.equals("rscd", ignoreCase = true) ||
                        it.equals("download", ignoreCase = true) ||
                        it.equals("x-amz-signature", ignoreCase = true)
                }
            ) {
                return true
            }
            val disp = runCatching { uri.getQueryParameter("response-content-disposition") }.getOrNull().orEmpty()
            if (disp.contains("attachment", ignoreCase = true)) {
                return true
            }
            if (checkExtension) {
                val lastSeg = uri.lastPathSegment.orEmpty().lowercase()
                val ext = lastSeg.substringAfterLast('.', "")
                if (ext in DOWNLOAD_HINT_EXTENSIONS) {
                    return true
                }
            }
            return false
        }

        private fun isSameSiteOrAllowedHost(initialHost: String?, targetHost: String?, allowedHosts: List<String>): Boolean {
            if (initialHost.isNullOrBlank() || targetHost.isNullOrBlank()) return false
            val a = initialHost.lowercase()
            val b = targetHost.lowercase()
            if (a == b) return true
            for (allowed in allowedHosts) {
                if (allowed == "*") continue
                val clean = allowed.lowercase()
                val aMatch = a == clean || a.endsWith(".$clean")
                val bMatch = b == clean || b.endsWith(".$clean")
                if (aMatch && bMatch) return true
            }
            return false
        }

        private const val IDENTITY_PROBE_SCRIPT = QUOTA_HOOK_INIT_SCRIPT + BLOB_DOWNLOAD_INIT_SCRIPT + """
            (() => {
              try {
                if (!window.__maamHooked) {
                  window.__maamHooked = true;
                  const saveVal = (el) => {
                    if (!el || typeof el.value !== 'string') return;
                    const v = el.value.trim();
                    if (/^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(v)) {
                      window.__maamTyped = v.toLowerCase();
                      try { sessionStorage.setItem('__maam_typed_identity__', window.__maamTyped); } catch (_) {}
                    }
                  };
                  document.addEventListener('input', (e) => saveVal(e.target), true);
                  document.addEventListener('change', (e) => saveVal(e.target), true);
                }
                document.querySelectorAll('input').forEach((el) => {
                  const v = (el.value || '').trim();
                  if (/^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(v)) {
                    window.__maamTyped = v.toLowerCase();
                    try { sessionStorage.setItem('__maam_typed_identity__', window.__maamTyped); } catch (_) {}
                  }
                });
                let typed = window.__maamTyped || '';
                try { typed = typed || sessionStorage.getItem('__maam_typed_identity__') || ''; } catch (_) {}
                const host = (location.hostname || '').toLowerCase();
                const path = (location.pathname || '').toLowerCase();
                const isCustom = Boolean(window.__maamIsCustom);
                const customHost = (window.__maamCustomHost || '').toLowerCase();
                const matchesDomain = (h, d) => Boolean(d) && (h === d || h.endsWith('.' + d));
                const baseDomain = (h) => {
                  const parts = (h || '').split('.').filter(Boolean);
                  return parts.length >= 2 ? parts.slice(-2).join('.') : h;
                };
                const customBase = isCustom ? baseDomain(customHost) : '';
                const isPrimary = isCustom
                  ? (matchesDomain(host, customHost) || matchesDomain(host, customBase))
                  : (host === 'muse.ai' || host.endsWith('.muse.ai') || host === 'app.hark.com' || host.endsWith('.hark.com') || host === 'cue.im' || host.endsWith('.cue.im') || host === 'manus.im' || host.endsWith('.manus.im') || host === 'doubao.com' || host.endsWith('.doubao.com'));
                const isExternalLoginHost =
                  host === 'meta.com' || host.endsWith('.meta.com') ||
                  host === 'facebook.com' || host.endsWith('.facebook.com') ||
                  host === 'appleid.apple.com' ||
                  (isCustom && (
                    matchesDomain(host, 'auth.openai.com') ||
                    matchesDomain(host, 'auth0.openai.com') ||
                    matchesDomain(host, 'accounts.anthropic.com') ||
                    matchesDomain(host, 'accounts.x.ai') ||
                    matchesDomain(host, 'login.microsoftonline.com') ||
                    matchesDomain(host, 'login.live.com') ||
                    matchesDomain(host, 'accounts.google.com')
                  ));
                const makeLoggedOut = () => {
                  window.__maamQuota = null;
                  window.__maamQuotaDetail = null;
                  try {
                    localStorage.removeItem('__maam_cached_quota__');
                    localStorage.removeItem('__maam_cached_quota_detail_v2__');
                  } catch (_) {}
                  return JSON.stringify({ auth: false, loggedOut: true, typed, email: '' });
                };
                const makeLoading = () => JSON.stringify({ auth: false, loggedOut: false, typed, email: '' });
                if (document.readyState === 'loading') {
                  return makeLoading();
                }
                const loginInputs = document.querySelectorAll('input[type="email"], input[type="password"], input[autocomplete="one-time-code"], input[placeholder*="邮箱"], input[placeholder*="手机"], input[placeholder*="email" i], input[placeholder*="phone" i]');
                const hasVisibleLoginInput = () => {
                  for (const inp of loginInputs) {
                    if (inp.disabled || inp.readOnly) continue;
                    const r = inp.getBoundingClientRect();
                    if (r.width > 20 && r.height > 15) return true;
                  }
                  return false;
                };
                const hasChatComposer = Array.from(document.querySelectorAll('textarea, [contenteditable="true"]')).some((el) => {
                  if (el.disabled || el.readOnly) return false;
                  const r = el.getBoundingClientRect();
                  return r.width > 120 && r.height > 20;
                });
                if (isExternalLoginHost) {
                  if (/^\/(login|signin|signup|auth)\b/.test(path) || hasVisibleLoginInput()) {
                    return makeLoggedOut();
                  }
                  return makeLoading();
                }
                if (!isPrimary) {
                  return makeLoading();
                }
                if (host === 'cue.im' || host.endsWith('.cue.im')) {
                  const hasCueTok = /(?:^|;\s*)(?:cue_session_id|session_id)=[^;]+/.test(document.cookie || '');
                  if (path === '/' || path === '') {
                    if (!hasCueTok) {
                      location.replace('/login?from=desktop&type=signIn&desktopAgents=1&redirectUrl=' + encodeURIComponent('https://cue.im/login-success?desktopAgents=1&agentsScheme=cue'));
                      return makeLoggedOut();
                    }
                    location.replace('/login-success?desktopAgents=1&agentsScheme=cue');
                    return makeLoading();
                  }
                }
                if (/^\/(login|signin|signup|auth|sso|verify-phone)(?:\/|$)/.test(path)) {
                  return makeLoggedOut();
                }
                const bodyText = (document.body && document.body.innerText) || '';
                const isDomLoginSuspected =
                  (!hasChatComposer && !/^\/(settings|profile|account)\b/.test(path) && hasVisibleLoginInput()) ||
                  (!hasChatComposer && /登录或创建账户|Log in or sign up|Sign in to|登录以继续|通过 Google 继续|Continue with Google|通过 Apple 继续|Continue with Apple/i.test(bodyText));
                if (isDomLoginSuspected) {
                  if (host.endsWith('muse.ai')) {
                    const mState = window.__maamMuseAuth || (window.__maamMuseAuth = { status: 'unknown', checkedAt: 0, inflight: false });
                    const nowMuseTs = Date.now();
                    if (!mState.inflight && (!mState.checkedAt || nowMuseTs - mState.checkedAt > 8000)) {
                      mState.inflight = true;
                      const fetchFn = window.__maamOrigFetch || window.fetch;
                      fetchFn.call(window, '/api/auth/check', {
                        method: 'POST',
                        credentials: 'include',
                        cache: 'no-store'
                      }).then(r => {
                        mState.checkedAt = Date.now();
                        if (r && (r.status === 401 || r.status === 403)) {
                          mState.status = 'invalid';
                        } else if (r && r.ok) {
                          mState.status = 'ok';
                        }
                      }).catch(() => {
                        mState.checkedAt = Date.now();
                      }).finally(() => {
                        mState.inflight = false;
                      });
                    }
                    if (mState.status === 'invalid') {
                      return makeLoggedOut();
                    }
                    if (mState.status !== 'ok') {
                      return makeLoading();
                    }
                  } else {
                    return makeLoggedOut();
                  }
                }
                if (document.readyState !== 'complete') {
                  return makeLoading();
                }
                if (host === 'doubao.com' || host.endsWith('.doubao.com')) {
                  const dbState = window.__maamDoubaoAuth || (window.__maamDoubaoAuth = { status: 'unknown', checkedAt: 0, inflight: false, name: '', avatar: '' });
                  const nowTs = Date.now();
                  if (!dbState.inflight && (!dbState.checkedAt || nowTs - dbState.checkedAt > 8000)) {
                    dbState.inflight = true;
                    const fetchFn = window.__maamOrigFetch || window.fetch;
                    fetchFn.call(window, 'https://www.doubao.com/passport/account/info/v2/?aid=1068172', {
                      credentials: 'include',
                      cache: 'no-store'
                    }).then(r => (r && r.ok ? r.json() : null)).then(j => {
                      dbState.checkedAt = Date.now();
                      const uid = j && j.data && j.data.user_id_str ? String(j.data.user_id_str).trim() : '';
                      if (j && j.message === 'success' && uid) {
                        dbState.status = 'ok';
                        dbState.name = String(j.data.screen_name || j.data.name || j.data.mobile || '').trim();
                        dbState.avatar = String(j.data.avatar_url || '').trim();
                      } else {
                        dbState.status = 'invalid';
                      }
                    }).catch(() => {
                      dbState.checkedAt = Date.now();
                    }).finally(() => {
                      dbState.inflight = false;
                    });
                  }
                  if (dbState.status === 'invalid') {
                    return makeLoggedOut();
                  }
                  if (dbState.status !== 'ok') {
                    return makeLoading();
                  }
                  return JSON.stringify({ auth: true, loggedOut: false, typed: dbState.name || typed, email: '', avatar: dbState.avatar || '', quotaText: '', quotaPct: null, quotaDetail: '' });
                }
                const bad = /^(support|privacy|help|legal|press|noreply|no-reply|info|security|contact|abuse|feedback|sales|terms)@/i;
                const re = /[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/g;
                // Email evidence only from the account API response or
                // an explicit data-email attribute. Never from chat
                // body text, aria/title text, or localStorage: those
                // can name somebody else and would send the user to
                // connect the wrong account.
                const candidates = [];
                if (window.__maamApiEmail) candidates.push(window.__maamApiEmail);
                document.querySelectorAll('[data-email]').forEach((el) => {
                  const raw = el.getAttribute('data-email') || '';
                  const m = raw.match(re);
                  if (m) candidates.push(...m);
                });
                const extractAvatar = () => {
                  const list = document.querySelectorAll('[data-hatch-media-owner="avatar-layer"], [data-hatch-avatar-host] img, [data-hatch-avatar-host] video, [class*="hatch-avatar"] img, [class*="avatar" i] img');
                  for (const el of list) {
                    if (el.closest && el.closest('.landing-rebus-avatar-slot')) continue;
                    const r = el.getBoundingClientRect();
                    if (r.width < 16 || r.height < 16 || r.width > 520) continue;
                    try {
                      const sw = el.tagName === 'VIDEO' ? el.videoWidth : el.naturalWidth;
                      const sh = el.tagName === 'VIDEO' ? el.videoHeight : el.naturalHeight;
                      if (!sw || !sh) continue;
                      const c = document.createElement('canvas');
                      c.width = 72; c.height = 72;
                      const ctx = c.getContext('2d');
                      if (!ctx) continue;
                      const side = Math.min(sw, sh);
                      ctx.drawImage(el, (sw - side) / 2, (sh - side) / 2, side, side, 0, 0, 72, 72);
                      const px = ctx.getImageData(0, 0, 72, 72).data;
                      let vis = 0;
                      for (let i = 3; i < px.length; i += 64) { if (px[i] > 12 && ++vis >= 4) break; }
                      if (vis < 4) continue;
                      const d = c.toDataURL('image/webp', 0.85);
                      if (d && d.startsWith('data:image/')) return d;
                    } catch (_) {}
                  }
                  return '';
                };
                if ((host === 'cue.im' || host.endsWith('.cue.im') || host === 'manus.im' || host.endsWith('.manus.im')) && !window.__maamApiEmail && !window.__maamCueIdInflight) {
                  window.__maamCueIdInflight = true;
                  const fetchFn = window.__maamOrigFetch || window.fetch;
                  const mTok = (document.cookie || '').match(/(?:^|;\s*)(?:cue_session_id|session_id)=([^;]+)/);
                  const tok = mTok ? decodeURIComponent(mTok[1]).trim() : '';
                  Promise.resolve(tok ? fetchFn.call(window, 'https://api.manus.im/user.v1.UserService/UserInfo', {
                    method: 'POST',
                    credentials: 'include',
                    cache: 'no-store',
                    headers: {
                      'Content-Type': 'application/json',
                      'Connect-Protocol-Version': '1',
                      'x-product-name': 'manus-agents',
                      'x-client-type': 'web',
                      authorization: 'Bearer ' + tok
                    },
                    body: '{}'
                  }) : null).then(r => (r && r.ok ? r.json() : null)).then(j => {
                    if (j && typeof j.email === 'string' && j.email.includes('@')) {
                      window.__maamApiEmail = j.email.trim().toLowerCase();
                    }
                  }).catch(() => {}).finally(() => {
                    window.__maamCueIdInflight = false;
                  });
                }
                if ((host === 'muse.ai' || host.endsWith('.muse.ai')) && !window.__maamQuotaInflight && (!window.__maamQuotaFetchedAt || Date.now() - window.__maamQuotaFetchedAt > 90000)) {
                  const tpGlobal = globalThis.TURBOPACK;
                  if (tpGlobal && !Array.isArray(tpGlobal) && typeof tpGlobal.push === 'function') {
                    window.__maamQuotaInflight = true;
                    (async () => {
                      try {
                        if (!window.__maamTp) {
                          tpGlobal.push(['__maam_init__', 999999991, (ctx) => { window.__maamTp = ctx; }]);
                          tpGlobal.push(['__maam_run__', { otherChunks: [], runtimeModuleIds: [999999991] }]);
                        }
                        const tp = window.__maamTp;
                        if (!tp) return;
                        if (!window.__maamSubActionId && !window.__maamScriptsScanned) {
                          window.__maamScriptsScanned = true;
                          const fetchFn = window.__maamOrigFetch || window.fetch;
                          for (const sc of document.querySelectorAll('script[src*="/_next/static/"]')) {
                            if (!sc.src) continue;
                            try {
                              const txt = await fetchFn.call(window, sc.src, { cache: 'force-cache' }).then((r) => r.text());
                              const mPre = txt.match(/\.A\((\d+)\)\.then\(\(\{preloadHatchSettingsData\b/);
                              if (mPre) window.__maamPreloadModId = parseInt(mPre[1], 10);
                              const mAct = txt.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
                              if (mAct) window.__maamSubActionId = mAct[1];
                            } catch (_) {}
                          }
                        }
                        if (window.__maamPreloadModId && !window.__maamSubActionId && typeof tp.A === 'function') {
                          const origPush = tpGlobal.push.bind(tpGlobal);
                          tpGlobal.push = (...items) => {
                            for (const ch of items) {
                              if (!Array.isArray(ch)) continue;
                              for (let i = 0; i < ch.length; i++) {
                                if (typeof ch[i] === 'function') {
                                  const src = String(ch[i]);
                                  const m = src.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
                                  if (m) window.__maamSubActionId = m[1];
                                }
                              }
                            }
                            return origPush(...items);
                          };
                          await tp.A(window.__maamPreloadModId).catch(() => {});
                        }
                        let callServerFn = null;
                        if (tp.c && typeof tp.c.values === 'function') {
                          for (const m of tp.c.values()) {
                            if (m && m.exports && typeof m.exports.callServer === 'function') {
                              callServerFn = m.exports.callServer;
                              break;
                            }
                          }
                        }
                        const aid = window.__maamSubActionId || '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
                        if (callServerFn && aid && typeof window.__maamMapSub === 'function') {
                          const res = await callServerFn(aid, [{ includeAgreement: true }]);
                          const mapped = window.__maamMapSub(res);
                          if (mapped) {
                            window.__maamQuotaFetchedAt = Date.now();
                            if (typeof window.__maamSaveDetail === 'function') {
                              window.__maamSaveDetail(mapped);
                            } else {
                              window.__maamQuotaDetail = mapped;
                              try { localStorage.setItem('__maam_cached_quota_detail_v2__', JSON.stringify(mapped)); } catch (_) {}
                            }
                          }
                        }
                      } catch (_) {
                      } finally {
                        window.__maamQuotaInflight = false;
                      }
                    })();
                  }
                }
                if ((host === 'app.hark.com' || host.endsWith('.hark.com')) && typeof window.__maamRefreshHarkQuota === 'function') {
                  window.__maamRefreshHarkQuota(false);
                }
                let qText = isCustom ? '' : '正在同步额度…';
                let qPct = -1;
                let qDetailStr = '';
                let dObj = isCustom ? null : (window.__maamQuotaDetail || null);
                if (!isCustom && !dObj) {
                  try {
                    const cached = localStorage.getItem('__maam_cached_quota_detail_v2__');
                    if (cached) dObj = JSON.parse(cached);
                  } catch (_) {}
                }
                if ((!dObj || !dObj.planLabel) && host.endsWith('hark.com')) {
                  const mDaily = bodyText.match(/(?:已使用每日上限的\s*(\d+(?:\.\d+)?)\s*%|(\d+(?:\.\d+)?)\s*%\s*of\s*daily\s*limit\s*used)/i);
                  const mMonthly = bodyText.match(/(?:已使用每月上限的\s*(\d+(?:\.\d+)?)\s*%|(\d+(?:\.\d+)?)\s*%\s*of\s*monthly\s*limit\s*used)/i);
                  if (mDaily || mMonthly) {
                    const dPct = mDaily ? Math.max(0, Math.min(100, Math.round(parseFloat(mDaily[1] || mDaily[2])))) : null;
                    const mPct = mMonthly ? Math.max(0, Math.min(100, Math.round(parseFloat(mMonthly[1] || mMonthly[2])))) : null;
                    const mDailyReset = bodyText.match(/(?:每日重置|Daily reset)[\s:：·]*([^\n\r]{2,28})/i);
                    const mMonthlyReset = bodyText.match(/(?:每月重置|Monthly reset)[\s:：·]*([^\n\r]{2,28})/i);
                    const fmtDomReset = (m) => {
                      if (!m || !m[1]) return null;
                      const s = m[1].trim();
                      return s ? (s.endsWith('重置') ? s : (s + ' 重置')) : null;
                    };
                    dObj = dPct !== null
                      ? {
                          planLabel: '每日上限',
                          planValue: '已使用 ' + dPct + '%',
                          planSubtext: fmtDomReset(mDailyReset),
                          planUsedPercent: dPct,
                          extraLabel: mPct !== null ? '每月上限' : null,
                          extraValue: mPct !== null ? ('已使用 ' + mPct + '%') : null,
                          extraSubtext: mPct !== null ? fmtDomReset(mMonthlyReset) : null,
                          extraUsedPercent: mPct
                        }
                      : {
                          planLabel: '每月上限',
                          planValue: '已使用 ' + mPct + '%',
                          planSubtext: fmtDomReset(mMonthlyReset),
                          planUsedPercent: mPct,
                          extraLabel: null,
                          extraValue: null,
                          extraSubtext: null,
                          extraUsedPercent: null
                        };
                    if (typeof window.__maamSaveDetail === 'function') window.__maamSaveDetail(dObj);
                  }
                }
                if ((!dObj || !dObj.planLabel) && host.endsWith('hark.com')) {
                  const creditEls = document.querySelectorAll('[class*="credit" i], [class*="usage" i], [data-testid*="credit"], [data-testid*="usage"]');
                  for (const el of creditEls) {
                    const txt = (el.innerText || '').trim();
                    const m = txt.match(/(\d+(?:\.\d+)?)\s*\/\s*(\d+(?:\.\d+)?)/);
                    if (m) {
                      const cur = parseFloat(m[1]);
                      const max = parseFloat(m[2]);
                      if (max > 0) {
                        const pct = Math.max(0, Math.min(100, Math.round((cur / max) * 100)));
                        dObj = {
                          planLabel: 'Hark 用量',
                          planValue: '已使用 ' + pct + '%',
                          planSubtext: '当前 ' + cur + ' / ' + max,
                          planUsedPercent: pct,
                          extraLabel: null,
                          extraValue: null,
                          extraSubtext: null,
                          extraUsedPercent: null
                        };
                        if (typeof window.__maamSaveDetail === 'function') window.__maamSaveDetail(dObj);
                        break;
                      }
                    }
                  }
                }
                if (!isCustom && dObj && dObj.planLabel) {
                  window.__maamQuotaDetail = dObj;
                  qText = dObj.planValue || dObj.planLabel;
                  if (typeof dObj.planUsedPercent === 'number') qPct = Math.max(0, 100 - dObj.planUsedPercent);
                  qDetailStr = JSON.stringify(dObj);
                } else if (!isCustom) {
                  let qObj = window.__maamQuota || null;
                  if (!qObj) {
                    try {
                      const cachedQ = localStorage.getItem('__maam_cached_quota__');
                      if (cachedQ) qObj = JSON.parse(cachedQ);
                    } catch (_) {}
                  }
                  if (qObj && qObj.text) {
                    window.__maamQuota = qObj;
                    qText = qObj.text;
                    if (typeof qObj.pct === 'number') qPct = qObj.pct;
                  }
                }
                const av = extractAvatar();
                for (const c of candidates) {
                  const clean = c.toLowerCase();
                  if (!bad.test(clean) && !clean.endsWith('@example.com') && !clean.endsWith('@sentry.io')) {
                    return JSON.stringify({ auth: true, loggedOut: false, typed, email: clean, emailSource: (window.__maamApiEmail && clean === window.__maamApiEmail) ? 'api' : 'data-email', avatar: av, quotaText: qText, quotaPct: qPct, quotaDetail: qDetailStr });
                  }
                }
                return JSON.stringify({ auth: true, loggedOut: false, typed, email: '', avatar: av, quotaText: qText, quotaPct: qPct, quotaDetail: qDetailStr });
              } catch (_) {
                return JSON.stringify({ auth: false, loggedOut: false, typed: '', email: '' });
              }
            })()
        """

        // Connect-intent capture at document start: a tap on a
        // Connect/Hubungkan button or link (connector card in chat,
        // connectors page, vault) is recorded natively with a
        // timestamp, so the OAuth/connect navigation that follows —
        // even async after a fetch, in a popup, iframe-driven, or as
        // a redirect — is routed external with the same-account
        // dialog for 30 seconds. Only the button label is sent.
        private const val CONNECT_INTENT_SCRIPT = """
            (() => {
              try {
                if (window.__maamConnectIntentHooked) return;
                window.__maamConnectIntentHooked = true;
                const PROVIDERS = [
                  ['google-drive', /google\s*drive/i],
                  ['google-calendar', /google\s*calendar/i],
                  ['google-docs', /google\s*docs/i],
                  ['gmail', /gmail|google\s*mail/i],
                  ['github', /github/i],
                  ['gitlab', /gitlab/i],
                  ['bitbucket', /bitbucket/i],
                  ['microsoft', /microsoft|outlook|onedrive|teams/i],
                  ['notion', /notion/i],
                  ['slack', /slack/i],
                  ['discord', /discord/i],
                  ['linkedin', /linkedin/i],
                  ['facebook', /facebook/i],
                  ['instagram', /instagram/i],
                  ['spotify', /spotify/i],
                  ['dropbox', /dropbox/i],
                  ['zoom', /zoom/i],
                  ['figma', /figma/i],
                  ['canva', /canva/i],
                  ['airtable', /airtable/i],
                  ['asana', /asana/i],
                  ['todoist', /todoist/i],
                  ['trello', /trello/i],
                  ['evernote', /evernote/i],
                  ['box', /\bbox\b/i],
                  ['clickup', /clickup/i],
                  ['monday', /monday\.com|monday/i],
                  ['linear', /linear/i],
                  ['miro', /miro/i],
                  ['atlassian', /atlassian|jira|confluence/i],
                  ['salesforce', /salesforce/i],
                  ['hubspot', /hubspot/i],
                  ['stripe', /stripe/i],
                  ['supabase', /supabase/i],
                  ['vercel', /vercel/i],
                  ['netlify', /netlify/i],
                  ['twitter', /twitter|\bx\b/i],
                  ['apple', /apple/i],
                  ['google', /google/i],
                ];
                const detectSlug = (text) => {
                  const value = String(text || '');
                  for (const pair of PROVIDERS) {
                    if (pair[1].test(value)) return pair[0];
                  }
                  return '';
                };
                window.__maamDetectConnectorSlug = detectSlug;
                const labelOf = (el) => {
                  const raw = (el.getAttribute &&
                    (el.getAttribute('aria-label') || '')) ||
                    el.innerText || el.textContent || el.value || '';
                  return String(raw).replace(/\s+/g, ' ').trim();
                };
                const record = (source, label, slug, url) => {
                  try {
                    if (window.__maamConnectIntent &&
                        window.__maamConnectIntent.recordEvent) {
                      window.__maamConnectIntent.recordEvent(
                        JSON.stringify({
                          source: source,
                          label: String(label || '').slice(0, 120),
                          slug: slug || '',
                          url: url || '',
                        }));
                    }
                  } catch (_) {}
                };
                const isConnectUrl = (raw) => {
                  try {
                    const u = new URL(String(raw || ''), location.href);
                    const path = u.pathname.toLowerCase();
                    return path.indexOf('/connectors/connect') >= 0 ||
                      path.indexOf('/vault/connect') >= 0 ||
                      /\/oauth|\/authorize/.test(path) ||
                      u.hostname === 'accounts.google.com' ||
                      (u.searchParams.has('client_id') &&
                        u.searchParams.has('redirect_uri'));
                  } catch (_) { return false; }
                };
                const slugFromUrl = (raw) => {
                  try {
                    const u = new URL(String(raw || ''), location.href);
                    const parts = u.pathname.toLowerCase()
                      .split('/').filter(Boolean);
                    const idx = parts.lastIndexOf('connect');
                    if (idx >= 0 && parts[idx + 1]) return parts[idx + 1];
                  } catch (_) {}
                  return '';
                };
                // DOM card click capture (capture phase, never blocks).
                document.addEventListener('click', (event) => {
                  try {
                    let el = event.target;
                    for (let depth = 0; depth < 6 && el; depth++) {
                      const tag = (el.tagName || '').toUpperCase();
                      const role = el.getAttribute &&
                        el.getAttribute('role');
                      if (tag === 'BUTTON' || tag === 'A' ||
                          role === 'button' || tag === 'INPUT') {
                        const label = labelOf(el);
                        const href = el.href || '';
                        if (/^(connect|hubungkan)(\b|\s)/i.test(label) ||
                            isConnectUrl(href)) {
                          let card = '';
                          let slug = slugFromUrl(href) ||
                            detectSlug(label);
                          let node = el;
                          for (let d = 0; d < 6 && node; d++) {
                            const text = labelOf(node);
                            if (text.length > 1200) break;
                            if (!slug) slug = detectSlug(text);
                            const heading = node.querySelector &&
                              node.querySelector('h1,h2,h3,h4,strong');
                            if (heading) {
                              const headingText = labelOf(heading);
                              if (headingText && headingText !== label) {
                                card = headingText;
                                if (!slug) slug = detectSlug(card);
                                if (slug) break;
                              }
                            }
                            if (slug && card) break;
                            node = node.parentElement;
                          }
                          record('dom-card', card
                            ? label + ' | ' + card : label, slug, href);
                        }
                        return;
                      }
                      el = el.parentElement;
                    }
                  } catch (_) {}
                }, true);
                // Form POST to a connect/OAuth action.
                document.addEventListener('submit', (event) => {
                  try {
                    const form = event.target;
                    const action = form && form.action;
                    if (action && isConnectUrl(action)) {
                      record('form', 'form-submit',
                        slugFromUrl(action), action);
                    }
                  } catch (_) {}
                }, true);
                // SPA history navigation to connect/OAuth URLs.
                const checkSpa = () => {
                  try {
                    if (isConnectUrl(location.href)) {
                      record('spa', location.pathname,
                        slugFromUrl(location.href), location.href);
                    }
                  } catch (_) {}
                };
                for (const name of ['pushState', 'replaceState']) {
                  const original = history[name];
                  if (typeof original === 'function') {
                    history[name] = function () {
                      const result = original.apply(this, arguments);
                      setTimeout(checkSpa, 0);
                      return result;
                    };
                  }
                }
                window.addEventListener('popstate', checkSpa);
                // fetch/XHR observation only; never block or rewrite.
                const observeUrl = (source, raw) => {
                  try {
                    const u = new URL(String(raw || ''), location.href);
                    const path = u.pathname.toLowerCase();
                    if (path.indexOf('/connectors/connect') >= 0 ||
                        path.indexOf('/vault/connect') >= 0 ||
                        (path.indexOf('/connector') >= 0 &&
                          path.indexOf('/connect') >= 0)) {
                      record(source, path, slugFromUrl(u.href), '');
                    }
                  } catch (_) {}
                };
                if (typeof window.fetch === 'function') {
                  const originalFetch = window.fetch;
                  window.fetch = function () {
                    try {
                      const input = arguments[0];
                      observeUrl('fetch',
                        typeof input === 'string' ? input
                          : input && input.url);
                    } catch (_) {}
                    return originalFetch.apply(this, arguments);
                  };
                }
                if (typeof window.XMLHttpRequest === 'function') {
                  const originalOpen =
                    window.XMLHttpRequest.prototype.open;
                  window.XMLHttpRequest.prototype.open = function (
                      method, url) {
                    try { observeUrl('xhr', url); } catch (_) {}
                    return originalOpen.apply(this, arguments);
                  };
                }
                // Iframes pointed at connect/OAuth URLs.
                if (typeof MutationObserver === 'function' &&
                    document.documentElement) {
                  const observer = new MutationObserver((mutations) => {
                    for (const mutation of mutations) {
                      for (const node of mutation.addedNodes || []) {
                        const frames = [];
                        if (node.tagName === 'IFRAME') frames.push(node);
                        if (node.querySelectorAll) {
                          node.querySelectorAll('iframe')
                            .forEach((f) => frames.push(f));
                        }
                        for (const frame of frames) {
                          const src = frame.src || '';
                          if (src && isConnectUrl(src)) {
                            record('iframe', 'iframe',
                              slugFromUrl(src), src);
                          }
                        }
                      }
                    }
                  });
                  observer.observe(document.documentElement, {
                    childList: true, subtree: true,
                  });
                }
              } catch (_) {}
            })();
        """

        // Connector-status probe; __SLUG_JSON__/__LABEL_JSON__/__TERMS_JSON__
        // are substituted per connector. See buildConnectorProbeScript.
        private const val CONNECTOR_PROBE_SCRIPT = """
            /*MAAM_CONN_PROBE_START*/
            (function () {
              try {
                var slug = __SLUG_JSON__;
                var label = __LABEL_JSON__;
                var terms = __TERMS_JSON__;
                function norm(s) {
                  return String(s == null ? '' : s).toLowerCase()
                    .replace(/[^a-z0-9]+/g, ' ').trim();
                }
                var slugNorm = norm(slug);
                var labelNorm = norm(label);
                var connRe = /\b(connected|terhubung|disconnect|putuskan|linked)\b/i;

                // ---- Tier 1: strict same-origin JSON parsing ----
                // Counts only when one object names this exact connector
                // AND carries an explicit connected/status field.
                function idMatches(v) {
                  if (typeof v !== 'string') return false;
                  var n = norm(v);
                  if (!n) return false;
                  return n === slugNorm || n === labelNorm ||
                    n.replace(/ /g, '') === slugNorm.replace(/ /g, '');
                }
                function statusOf(o) {
                  var boolKeys = ['connected', 'is_connected', 'isconnected',
                    'linked', 'is_linked', 'authorized', 'is_authorized'];
                  var strKeys = ['status', 'state', 'connection_status',
                    'connectionstatus', 'connection_state'];
                  for (var k in o) {
                    if (!Object.prototype.hasOwnProperty.call(o, k)) continue;
                    var lk = k.toLowerCase();
                    if (boolKeys.indexOf(lk) >= 0 && typeof o[k] === 'boolean') {
                      return o[k] ? 'connected' : 'not_connected';
                    }
                    if (strKeys.indexOf(lk) >= 0 && typeof o[k] === 'string') {
                      var v = norm(o[k]);
                      if (v === 'connected' || v === 'active' ||
                          v === 'linked' || v === 'authorized' ||
                          v === 'ready') return 'connected';
                      if (v === 'disconnected' || v === 'not connected' ||
                          v === 'inactive' || v === 'unlinked' ||
                          v === 'unauthorized') return 'not_connected';
                    }
                  }
                  return null;
                }
                function parseJsonStatus(text) {
                  var root;
                  try { root = JSON.parse(text); } catch (_) { return null; }
                  var budget = 4000;
                  var idKeys = ['slug', 'id', 'name', 'provider', 'service',
                    'type', 'connector', 'connector_slug', 'connectorslug',
                    'key'];
                  function walk(node, depth) {
                    if (!node || typeof node !== 'object' || depth > 6 ||
                        budget-- <= 0) return null;
                    if (Array.isArray(node)) {
                      for (var i = 0; i < node.length; i++) {
                        var r = walk(node[i], depth + 1);
                        if (r) return r;
                      }
                      return null;
                    }
                    // Keyed-by-slug shape: {"github": {"connected": true}}
                    for (var kk in node) {
                      if (!Object.prototype.hasOwnProperty.call(node, kk)) continue;
                      if (!idMatches(kk)) continue;
                      var kv = node[kk];
                      if (typeof kv === 'boolean') {
                        return kv ? 'connected' : 'not_connected';
                      }
                      if (kv && typeof kv === 'object') {
                        var kst = statusOf(kv);
                        if (kst) return kst;
                        var ksub = walk(kv, depth + 1);
                        if (ksub) return ksub;
                      }
                    }
                    var named = false;
                    for (var j = 0; j < idKeys.length; j++) {
                      if (idMatches(node[idKeys[j]])) { named = true; break; }
                    }
                    if (named) {
                      var acctKeys = ['connected_accounts', 'connections'];
                      for (var a = 0; a < acctKeys.length; a++) {
                        var accts = node[acctKeys[a]];
                        if (Array.isArray(accts) && accts.length > 0) {
                          return 'connected';
                        }
                      }
                      var st = statusOf(node);
                      if (st) return st;
                      var subs = ['connection', 'account', 'status_detail'];
                      for (var m = 0; m < subs.length; m++) {
                        var sub = node[subs[m]];
                        if (sub && typeof sub === 'object') {
                          var sst = statusOf(sub);
                          if (sst) return sst;
                        }
                      }
                    }
                    for (var k in node) {
                      if (!Object.prototype.hasOwnProperty.call(node, k)) continue;
                      var v = node[k];
                      if (v && typeof v === 'object') {
                        var rr = walk(v, depth + 1);
                        if (rr) return rr;
                      }
                    }
                    return null;
                  }
                  return walk(root, 0);
                }

                // ---- Tier 2: rendered DOM of this account's page ----
                function termIn(textLower) {
                  for (var i = 0; i < terms.length; i++) {
                    if (terms[i] && textLower.indexOf(terms[i]) >= 0) return true;
                  }
                  return false;
                }
                function isConnectButtonText(t) {
                  var n = norm(t);
                  return n === 'connect' || n === 'hubungkan' ||
                    n === 'connect ' + labelNorm ||
                    n === 'hubungkan ' + labelNorm;
                }
                function domStatus() {
                  if (typeof document === 'undefined' || !document.querySelectorAll) {
                    return { state: 'unknown', source: 'none', evidence: '' };
                  }
                  // Scoped connector cards only: a container that
                  // names this connector in a heading/label AND has
                  // its own Connect/Disconnect/Connected control.
                  // Chat message text mentioning the provider and
                  // "connected" never counts.
                  var controls = document.querySelectorAll(
                    'a,button,[role="button"]');
                  var sawConnectBtn = false;
                  for (var i = 0; i < controls.length && i < 2000; i++) {
                    var control = controls[i];
                    var ct = (control.innerText ||
                      control.textContent || '').trim();
                    if (!ct || ct.length > 80) continue;
                    var isConnect = isConnectButtonText(ct);
                    var isDisconnect = /^(disconnect|putuskan|connected|terhubung)\b/i
                      .test(ct);
                    if (!isConnect && !isDisconnect) continue;
                    var node = control;
                    var namedCard = termIn(ct.toLowerCase());
                    for (var d = 0; d <= 5 && node && !namedCard; d++) {
                      var text = (node.innerText ||
                        node.textContent || '').trim();
                      if (text.length > 900) break;
                      var heading = node.querySelector &&
                        node.querySelector('h1,h2,h3,h4,strong');
                      var headingText = heading
                        ? (heading.innerText || heading.textContent || '')
                        : '';
                      if (headingText && termIn(headingText.toLowerCase())) {
                        namedCard = true;
                        break;
                      }
                      node = node.parentElement;
                    }
                    if (!namedCard) continue;
                    if (isDisconnect) {
                      return { state: 'connected', source: 'dom',
                        evidence: 'card-control:' + ct.slice(0, 40) };
                    }
                    sawConnectBtn = true;
                  }
                  if (sawConnectBtn) {
                    return { state: 'not_connected', source: 'dom',
                      evidence: 'connect-button' };
                  }
                  return { state: 'unknown', source: 'none', evidence: '' };
                }

                // ---- Tier 3: /connectors HTML text (async, stored) ----
                function pageTextStatus(html) {
                  var text = String(html || '')
                    .replace(/<script[\s\S]*?<\/script>/gi, ' ')
                    .replace(/<style[\s\S]*?<\/style>/gi, ' ')
                    .replace(/<[^>]+>/g, ' ')
                    .replace(/\s+/g, ' ');
                  var lower = text.toLowerCase();
                  var sawConnect = false;
                  for (var i = 0; i < terms.length; i++) {
                    var term = terms[i];
                    if (!term) continue;
                    var idx = lower.indexOf(term);
                    var guard = 0;
                    while (idx >= 0 && guard++ < 20) {
                      var win = text.slice(Math.max(0, idx - 200), idx + 350);
                      if (connRe.test(win)) sawConnect = sawConnect; // page text never confirms
                      if (/\b(connect|hubungkan)\b/i.test(win)) sawConnect = true;
                      idx = lower.indexOf(term, idx + term.length);
                    }
                  }
                  return sawConnect ? 'not_connected' : null;
                }

                function kickAsync() {
                  if (typeof fetch !== 'function') return;
                  var busy = window.__maamConnVerifyBusy;
                  if (busy && busy.slug === slug &&
                      Date.now() - busy.ts < 10000) return;
                  window.__maamConnVerifyBusy =
                    { slug: slug, ts: Date.now() };
                  var urls = [];
                  try {
                    var entries = performance.getEntriesByType('resource');
                    for (var i = 0; i < entries.length; i++) {
                      var u = entries[i].name || '';
                      var parsed;
                      try { parsed = new URL(u); } catch (_) { continue; }
                      var hostOk = parsed.origin === location.origin ||
                        parsed.hostname === 'agent.meta.ai' ||
                        parsed.hostname === 'muse.ai';
                      if (!hostOk) continue;
                      var path = parsed.pathname.toLowerCase();
                      if (!/connector|vault/.test(path)) continue;
                      if (/(connect\/|oauth|authorize|callback|disconnect|logout|delete)/.test(path)) continue;
                      if (urls.indexOf(u) < 0) urls.push(u);
                    }
                  } catch (_) {}
                  var candidates = [
                    location.origin + '/api/connectors',
                    'https://agent.meta.ai/api/connectors',
                    'https://muse.ai/api/connectors'
                  ];
                  for (var c = 0; c < candidates.length; c++) {
                    if (urls.indexOf(candidates[c]) < 0) {
                      urls.push(candidates[c]);
                    }
                  }
                  urls = urls.slice(0, 8);
                  var done = function () {
                    var b = window.__maamConnVerifyBusy;
                    if (b && b.slug === slug) {
                      window.__maamConnVerifyBusy = null;
                    }
                  };
                  var fetchTimed = function (url, options) {
                    options = options || {};
                    if (typeof AbortController === 'function') {
                      var controller = new AbortController();
                      options.signal = controller.signal;
                      setTimeout(function () {
                        try { controller.abort(); } catch (_) {}
                      }, 6000);
                    }
                    return fetch(url, options);
                  };
                  var store = function (state, source, evidence) {
                    window.__maamConnVerify = {
                      slug: slug, state: state, source: source,
                      evidence: evidence, ts: Date.now()
                    };
                  };
                  var tryPage = function () {
                    fetchTimed(location.origin + '/connectors', {
                      method: 'GET', credentials: 'include',
                      cache: 'no-store', headers: { Accept: 'text/html' }
                    }).then(function (r) {
                      return r && r.ok ? r.text() : null;
                    }).then(function (html) {
                      if (html) {
                        var st = pageTextStatus(html);
                        if (st) store(st, 'page', '/connectors');
                      }
                      done();
                    }).catch(done);
                  };
                  var tryNext = function (idx) {
                    if (idx >= urls.length) { tryPage(); return; }
                    var url = urls[idx];
                    var statusCode = 0;
                    fetchTimed(url, {
                      method: 'GET', credentials: 'include',
                      cache: 'no-store',
                      headers: { Accept: 'application/json' }
                    }).then(function (r) {
                      statusCode = r ? r.status : 0;
                      return r && r.ok ? r.text() : null;
                    }).then(function (text) {
                      var st = text ? parseJsonStatus(text) : null;
                      if (st) {
                        var evidencePath = url;
                        try {
                          var pu = new URL(url);
                          evidencePath = pu.hostname + pu.pathname;
                        } catch (_) {}
                        store(st, 'api',
                          'GET ' + evidencePath + ' ' + statusCode);
                        done();
                      } else {
                        tryNext(idx + 1);
                      }
                    }).catch(function () { tryNext(idx + 1); });
                  };
                  tryNext(0);
                }

                var prev = window.__maamConnVerify;
                if (prev && (!prev.ts || Date.now() - prev.ts > 90000)) {
                  prev = null;
                  window.__maamConnVerify = null;
                }
                var result = { state: 'unknown', source: 'none', evidence: '' };
                if (prev && prev.slug === slug && prev.source === 'api' &&
                    (prev.state === 'connected' ||
                     prev.state === 'not_connected')) {
                  result = { state: prev.state, source: 'api',
                    evidence: prev.evidence || '' };
                } else {
                  var dom = domStatus();
                  if (dom.state !== 'unknown') {
                    result = dom;
                  } else if (prev && prev.slug === slug &&
                      prev.source === 'page' &&
                      prev.state === 'not_connected') {
                    result = { state: prev.state, source: 'page',
                      evidence: prev.evidence || '' };
                  }
                }
                kickAsync();
                return JSON.stringify(result);
              } catch (e) {
                return JSON.stringify({ state: 'unknown', source: 'none',
                  evidence: String((e && e.message) || e).slice(0, 80) });
              }
            })()
            /*MAAM_CONN_PROBE_END*/
        """
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AccountSessionLanguage.init(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Edge-to-edge + our own IME inset padding (buildNativeHierarchy)
        // replaces adjustResize; keeping both double-counted the
        // keyboard height and squeezed the WebView (and the site's
        // bottom bar) on some OEM builds.
        window.setSoftInputMode(
            android.view.WindowManager.LayoutParams
                .SOFT_INPUT_ADJUST_NOTHING)
        AccountSessionCoordinator.attachActivity(this)
        buildNativeHierarchy()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (customView != null) {
                        hideFullscreenCustomView()
                        return
                    }
                    val popup = popupWebView
                    if (popup != null) {
                        if (popup.canGoBack()) {
                            popup.goBack()
                        } else {
                            destroyPopupWebView()
                        }
                        return
                    }
                    // Main frame may be on an OAuth/external page reached by a
                    // redirect chain; Back should walk history back to the
                    // account page instead of leaving the account entirely.
                    val main = mainWebView
                    val spec = currentSpec
                    if (main != null && spec != null && main.canGoBack() &&
                        !AccountSessionCoordinator.hostMatchesAllowed(
                            main.url?.let(Uri::parse),
                            spec.allowedHosts,
                        )
                    ) {
                        main.goBack()
                        return
                    }
                    returnToAccountList()
                }
            },
        )

        val resolvedSpec = if (savedInstanceState != null) {
            AccountSessionCoordinator.recoverSpecOnActivityRecreate()
        } else {
            AccountSessionCoordinator.currentActiveSpec()
        }

        if (resolvedSpec == null) {
            closingFromManager = true
            finish()
            return
        }

        bindSessionSpec(resolvedSpec)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(Bundle())
    }

    override fun onResume() {
        super.onResume()
        val spec = currentSpec
        if (spec != null && !spec.proxyUrl.isNullOrBlank() && proxyOwner?.get() !== this) {
            applyAndroidProxyIfNeeded(spec) {}
        }
        mainWebView?.onResume()
        popupWebView?.onResume()
        if (mainInputEnabled) spec?.let(::startIdentityProbeLoop)
        // Returned from the phone browser / Custom Tab (or reopened the
        // account after the process died there): refresh connector status.
        checkExternalAuthReturn()
    }

    override fun onPause() {
        if (pendingExternalAuth != null) {
            // Actually leaving for the browser; the next onResume is the
            // return, not the launch itself.
            externalAuthLeftApp = true
        }
        snapshotLegacyVaultIfNeeded(currentSpec, mainWebView?.url)
        stopIdentityProbeLoop()
        mainWebView?.onPause()
        popupWebView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        val spec = currentSpec
        cancelDownloadBannerTimer()
        cancelPendingWebPermissionRequest()
        releaseSessionViews()
        clearAndroidProxyOverride()
        downloadExecutor.shutdownNow()
        probeExecutor.shutdownNow()
        AccountSessionCoordinator.detachActivity(this)
        if (!closingFromManager && isFinishing && spec != null) {
            AccountSessionCoordinator.emitActivityClosed(spec.switchSeq, spec.viewInstanceId)
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    private fun buildNativeHierarchy() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F7F7F7"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Toolbar pinned to the very top, webview fills the rest —
            // exactly the pre-regression arrangement.
            gravity = Gravity.TOP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP,
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#EDEDED"))
            setPadding(dp(10), dp(6), dp(12), dp(6))
            minimumHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(56),
            )
        }

        // Icon-only back button (arrow), same 44dp touch target and
        // alignment as the puzzle/Refresh buttons on the right. The
        // account name title that used to sit in the middle is gone;
        // a flexible spacer keeps back left and puzzle+Refresh right.
        backBtn = Button(this).apply {
            text = "←"
            textSize = 18f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                dp(44),
                dp(44),
            )
            contentDescription = AccountSessionLanguage.textIdEn(
                "Kembali ke daftar akun",
                "Back to accounts",
            )
            setOnClickListener {
                if (popupWebView != null) {
                    destroyPopupWebView()
                } else {
                    returnToAccountList()
                }
            }
        }

        val topBarSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(44),
                1f,
            )
        }

        extensionsBtn = Button(this).apply {
            // Source-style stroke puzzle icon (same glyph as the manager
            // UI), not an emoji; the active count rides as button text.
            text = ""
            textSize = 13f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            gravity = Gravity.CENTER
            compoundDrawablePadding = dp(4)
            setCompoundDrawablesWithIntrinsicBounds(
                ContextCompat.getDrawable(
                    this@AccountWebActivity,
                    com.hendra.musemultiapp.session.R.drawable.ic_puzzle,
                ),
                null, null, null,
            )
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(44),
            )
            contentDescription = AccountSessionLanguage.textIdEn(
                "Ekstensi browser",
                "Browser extensions",
            )
            setOnClickListener { extensionPanel.showPanel() }
        }

        refreshBtn = Button(this).apply {
            textSize = 13f
            isAllCaps = false
            minHeight = dp(44)
            minimumHeight = dp(44)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(44),
            )
            setOnClickListener {
                val target = popupWebView ?: mainWebView
                if (target != null) {
                    if (target.url.isNullOrBlank()) {
                        currentSpec?.let { target.loadUrl(it.entryUrl) }
                    } else {
                        target.reload()
                    }
                }
            }
        }

        topBar.addView(backBtn)
        topBar.addView(topBarSpacer)
        topBar.addView(extensionsBtn)
        topBar.addView(refreshBtn)

        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        loadingView = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(36),
                dp(36),
                Gravity.CENTER,
            )
        }

        mainWebContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        contentFrame.addView(loadingView)
        contentFrame.addView(mainWebContainer)
        column.addView(topBar)
        column.addView(contentFrame)

        popupOverlayRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val popupHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#F2F5FA"))
            setPadding(dp(12), dp(6), dp(10), dp(6))
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        popupDomainLabel = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#111827"))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        closePopupBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            setOnClickListener {
                destroyPopupWebView()
            }
        }

        popupHeader.addView(popupDomainLabel)
        popupHeader.addView(closePopupBtn)

        popupWebContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        popupOverlayRoot.addView(popupHeader)
        popupOverlayRoot.addView(popupWebContainer)

        downloadBannerRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#CBD5E1"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                setMargins(dp(10), 0, dp(10), dp(10))
            }
        }

        downloadBannerText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#111827"))
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        downloadOpenBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openLastDownloadedFile() }
        }

        downloadDirBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openDownloadsFolder() }
        }

        connectorRetryBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { onConnectorRetryClicked() }
        }

        connectorCheckBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { onConnectorCheckClicked() }
        }

        connectorDiagBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { showConnectorDiagnostics() }
        }

        val closeBannerBtn = Button(this).apply {
            text = "✕"
            textSize = 12f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener { hideDownloadBanner() }
        }

        downloadBannerRoot.addView(downloadBannerText)
        downloadBannerRoot.addView(downloadOpenBtn)
        downloadBannerRoot.addView(downloadDirBtn)
        downloadBannerRoot.addView(connectorCheckBtn)
        downloadBannerRoot.addView(connectorRetryBtn)
        downloadBannerRoot.addView(connectorDiagBtn)
        downloadBannerRoot.addView(closeBannerBtn)

        fullscreenContainer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        root.addView(column)
        root.addView(popupOverlayRoot)
        root.addView(downloadBannerRoot)
        root.addView(fullscreenContainer)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val navBars = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars())
            // Clamp insets to sane bounds: a bogus huge inset (seen
            // on-device as the toolbar floating mid-screen over a blank
            // page) must never push the bar down or squeeze the webview
            // to nothing. Real status/navigation bars are well under
            // 80dp. The old bottom clamp (half the root height) let a
            // bogus or stale IME inset pad the content frame by up to
            // half the screen, shrinking the WebView viewport until
            // the site's own bottom bar (chat/feed/ideas/tasks/apps/
            // menu, fixed to the viewport bottom) was squeezed out.
            // Now: bottom padding is the navigation-bar inset, or the
            // IME inset only while the keyboard is actually visible.
            // With SOFT_INPUT_ADJUST_NOTHING (onCreate) the window is
            // not also resized for the keyboard, so the IME height is
            // counted exactly once and the WebView fills precisely to
            // above the system navigation bar / keyboard.
            val topInset = sysBars.top.coerceIn(0, dp(80))
            val leftInset = sysBars.left.coerceIn(0, dp(80))
            val rightInset = sysBars.right.coerceIn(0, dp(80))
            val navBottom = navBars.bottom.coerceIn(0, dp(80))
            val maxIme = if (root.height > 0) {
                (root.height * 3) / 5
            } else {
                dp(400)
            }
            val imeBottom = if (imeVisible) {
                ime.bottom.coerceIn(0, maxIme)
            } else {
                0
            }
            val bottomInset = maxOf(navBottom, imeBottom)
            val topBarLp = topBar.layoutParams as LinearLayout.LayoutParams
            topBarLp.height = dp(56) + topInset
            topBar.layoutParams = topBarLp
            topBar.minimumHeight = dp(56) + topInset
            topBar.setPadding(
                dp(10) + leftInset,
                dp(6) + topInset,
                dp(12) + rightInset,
                dp(6),
            )
            popupHeader.minimumHeight = dp(48) + topInset
            popupHeader.setPadding(
                dp(12) + leftInset,
                dp(6) + topInset,
                dp(10) + rightInset,
                dp(6),
            )
            contentFrame.setPadding(leftInset, 0, rightInset, bottomInset)
            popupWebContainer.setPadding(leftInset, 0, rightInset, bottomInset)
            val lp = downloadBannerRoot.layoutParams as FrameLayout.LayoutParams
            lp.setMargins(leftInset + dp(10), 0, rightInset + dp(10), bottomInset + dp(10))
            downloadBannerRoot.layoutParams = lp
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    private fun supportsMultiProfile(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun buildVaultUrls(spec: AndroidAccountSessionSpec): List<String> {
        // Include OAuth hosts so connector sign-in cookies (Google, GitHub,
        // ...) are snapshotted into this account's legacy vault and survive
        // account switches on devices without WebView multi-profile.
        val hosts = spec.allowedHosts + AccountSessionCoordinator.OAUTH_HOSTS
        val urls = ArrayList<String>(1 + hosts.size)
        urls.add(spec.entryUrl)
        for (h in hosts) {
            val clean = h.trim().trimStart('.').lowercase()
            if (clean.isNotEmpty() && !clean.startsWith("*")) {
                val url = "https://$clean/"
                if (url !in urls) urls.add(url)
            }
        }
        return urls
    }

    private fun flushAccountCookies(view: WebView?) {
        runCatching {
            val cm = if (supportsMultiProfile() && view != null) {
                WebViewCompat.getProfile(view).cookieManager
            } else {
                android.webkit.CookieManager.getInstance()
            }
            cm.flush()
        }
    }

    private fun snapshotLegacyVaultIfNeeded(spec: AndroidAccountSessionSpec?, currentUrl: String? = null) {
        if (spec == null || supportsMultiProfile()) return
        val urls = buildVaultUrls(spec)
        val visited = listOfNotNull(currentUrl?.takeIf { it.isNotBlank() })
        LegacyCookieVault.snapshotFromCookieManager(applicationContext, spec.uuid, urls, visited)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun bindSessionSpec(spec: AndroidAccountSessionSpec) {
        val hasMultiProfile = supportsMultiProfile()
        releaseSessionViews(keepPage = hasMultiProfile)
        if (!spec.proxyUrl.isNullOrBlank()) RecentAccountPages.discardAll()

        currentSpec = spec
        lastKnownAccountEmail = null
        lastKnownAccountEmailUuid = null
        lastKnownAccountEmailSource = ""
        capturedIdentityHint = null
        currentExtensionScript = spec.extensionScript
        extensionPanel.updateData(spec.extensionPanelJson)
        updateExtensionsButton()
        activeSessionGeneration.incrementAndGet()
        mainInputEnabled = false
        backBtn.contentDescription = AccountSessionLanguage.textIdEn(
            "Kembali ke daftar akun",
            "Back to accounts",
        )
        refreshBtn.text = AccountSessionLanguage.text("刷新", "Refresh")
        closePopupBtn.text = AccountSessionLanguage.text("关闭认证", "Close")
        downloadOpenBtn.text = AccountSessionLanguage.text("打开", "Open")
        downloadDirBtn.text = AccountSessionLanguage.text("下载目录", "Downloads")
        connectorRetryBtn.text = AccountSessionLanguage.textIdEn("Coba lagi", "Retry")
        connectorCheckBtn.text = AccountSessionLanguage.textIdEn("Cek status", "Check status")
        connectorDiagBtn.text = AccountSessionLanguage.textIdEn("Detail", "Details")
        loadingView.visibility = View.VISIBLE

        val cached = if (hasMultiProfile) RecentAccountPages.take(this, spec) else null
        var wv: WebView? = cached
        try {
            val created = wv ?: WebView(MutableContextWrapper(applicationContext))
            wv = created
            if (hasMultiProfile) {
                if (cached == null) WebViewCompat.setProfile(created, spec.uuid)
                val actualProfile = WebViewCompat.getProfile(created).name
                if (actualProfile != spec.uuid) {
                    created.destroy()
                    AccountSessionCoordinator.emitSessionFailed(
                        spec.switchSeq,
                        spec.viewInstanceId,
                        AccountSessionLanguage.text(
                            "Android WebView Profile 核对不匹配，已阻止加载",
                            "Android WebView profile verification failed",
                        ),
                    )
                    closingFromManager = true
                    finish()
                    return
                }
            }

            (created.context as MutableContextWrapper).baseContext = this
            created.visibility = View.INVISIBLE
            created.isFocusable = false
            created.isFocusableInTouchMode = false
            created.setOnTouchListener { _, _ -> !mainInputEnabled }

            configureAccountWebView(
                wv = created,
                spec = spec,
                supportMultipleWindows = true,
                applyInitialSettings = cached == null,
                isPopup = false,
            )

            var mainLoadFailed = false
            created.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    observeConnectRequest(request)
                    return null
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (view !== mainWebView || currentSpec !== spec) return
                    mainLoadFailed = false
                    committedAuthority = null
                    spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                        view.evaluateJavascript(tzScript, null)
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (view === mainWebView && currentSpec === spec && request.isForMainFrame) {
                        mainLoadFailed = true
                        committedAuthority = null
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (view === mainWebView && currentSpec === spec && request.isForMainFrame) {
                        mainLoadFailed = true
                        committedAuthority = null
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    if (!request.isForMainFrame) {
                        val subUri = request.url
                        if (subUri != null && connectIntentArmed(spec) &&
                            AccountSessionCoordinator.isExternalAuthUrl(subUri)
                        ) {
                            return openExternalAuthTab(
                                spec, subUri, isPopup = false)
                        }
                        return false
                    }
                    if (!ownsMainView(view, spec)) return true
                    return decideMainFrameOverride(view, spec, request, isPopup = false)
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    if (!ownsMainView(view, spec)) return
                    val boundOk = if (supportsMultiProfile()) {
                        runCatching { WebViewCompat.getProfile(view).name }.getOrDefault("") == spec.uuid
                    } else {
                        LegacyCookieVault.activeUuid(applicationContext) == spec.uuid
                    }
                    val uri = Uri.parse(url)
                    if (!boundOk) {
                        AccountSessionCoordinator.emitSessionFailed(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            AccountSessionLanguage.text(
                                "顶层页面来源或资料归属核验未通过，已回退管理页",
                                "Top-level page origin or profile ownership check failed",
                            ),
                        )
                        closeAndFinishFromManager()
                        return
                    }
                    if (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)) {
                        // OAuth/connect hop (accounts.google.com,
                        // github.com/login/oauth, ...) or a redirect chain
                        // that left the provider hosts. Do not kill the
                        // session and do not report it as the committed
                        // account page; just make it visible and usable so
                        // the user can finish signing in and be redirected
                        // back to the provider callback.
                        if (uri.scheme.equals("https", ignoreCase = true)) {
                            revealAuthPageLocally(view, uri.host.orEmpty())
                        }
                        return
                    }

                    committedAuthority = if (mainLoadFailed) null else uri.encodedAuthority
                    // Profile binding and allowed host were just verified
                    // above, so reveal here as well: the browser must open
                    // like it did before, even if the manager round-trip
                    // (updateAccountTitle) is delayed or lost.
                    revealCommittedSession(spec.switchSeq, spec.viewInstanceId, "")
                    AccountSessionCoordinator.emitPageCommitVisible(spec, url)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (!ownsMainView(view, spec)) return
                    snapshotLegacyVaultIfNeeded(spec, url)
                    flushAccountCookies(view)
                    warnIfGoogleBlockedWebView(view, url)
                    spec.desktopBridgeScript?.takeIf { it.isNotBlank() }?.let { bridgeJs ->
                        view.evaluateJavascript(bridgeJs, null)
                    }
                    // Fallback delivery: on WebViews with document-start
                    // support this is a no-op re-check (the runtime guard
                    // dedupes by content hash + URL); without it, this is
                    // what makes content scripts run at all.
                    currentExtensionScript?.takeIf { it.isNotBlank() }?.let { extJs ->
                        view.evaluateJavascript(extJs, null)
                    }
                    val runnable = identityProbeRunnable
                    if (runnable != null && mainInputEnabled &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        !probeAwaitingConfirm
                    ) {
                        uiHandler.removeCallbacks(runnable)
                        uiHandler.post(runnable)
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (view === mainWebView && currentSpec === spec) {
                        AccountSessionCoordinator.emitSessionFailed(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            AccountSessionLanguage.text(
                                "账号页面已被系统回收，请重新打开",
                                "Account page was reclaimed by the system. Please reopen.",
                            ),
                        )
                        closeAndFinishFromManager()
                    }
                    return true
                }
            }

            created.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    // Do not require isUserGesture: Connect flows commonly
                    // fetch an authorization URL first and call window.open
                    // after the await, when the gesture token has expired.
                    // The popup's first navigation is classified in
                    // decideMainFrameOverride (auth stays in-app, a plain
                    // external link goes to the system browser).
                    if (resultMsg == null) {
                        return false
                    }
                    if (!ownsMainView(view, spec)) return false
                    if (popupWebView != null) {
                        return routeExtraWindow(spec, resultMsg)
                    }
                    return createBoundAuthPopup(spec, resultMsg, isUserGesture)
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    uiHandler.post { handleWebPermissionRequest(request) }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest) {
                    if (pendingWebPermissionRequest === request) {
                        pendingWebPermissionRequest = null
                        pendingWebPermissionAllowedResources = null
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    hideFullscreenCustomView()
                    customView = view
                    customViewCallback = callback
                    fullscreenContainer.removeAllViews()
                    fullscreenContainer.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    fullscreenContainer.visibility = View.VISIBLE
                }

                override fun onHideCustomView() {
                    hideFullscreenCustomView()
                }

                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: FileChooserParams?,
                ): Boolean {
                    if (!ownsMainView(webView, spec)) {
                        filePathCallback.onReceiveValue(null)
                        return true
                    }
                    cancelPendingFileChooser()
                    pendingFilePathCallback = filePathCallback
                    val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    val primaryIntent = runCatching {
                        fileChooserParams?.createIntent()?.apply {
                            if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }.getOrNull()
                    if (primaryIntent != null && runCatching { fileChooserLauncher.launch(primaryIntent) }.isSuccess) {
                        return true
                    }
                    val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    if (runCatching { fileChooserLauncher.launch(fallbackIntent) }.isSuccess) {
                        return true
                    }
                    cancelPendingFileChooser()
                    return false
                }
            }

            mainWebView = created
            uiHandler.postDelayed({
                if (!isDestroyed && !isFinishing &&
                    mainWebView === created && currentSpec === spec &&
                    created.visibility != View.VISIBLE
                ) {
                    val currentUrl = created.url
                    val uri = currentUrl?.let(Uri::parse)
                    if (uri != null &&
                        AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
                    ) {
                        revealCommittedSession(spec.switchSeq, spec.viewInstanceId, "")
                    }
                }
            }, 10_000)
            mainWebContainer.addView(
                created,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            val restoredUrl = cached?.url
            val startNavigation = {
                applyAndroidProxyIfNeeded(spec) {
                    if (isDestroyed || isFinishing || !ownsMainView(created, spec)) return@applyAndroidProxyIfNeeded
                    if (restoredUrl == null) {
                        created.loadUrl(spec.entryUrl)
                    } else {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            created.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                        }
                        created.onResume()
                        spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                            created.evaluateJavascript(tzScript, null)
                        }
                        spec.desktopBridgeScript?.takeIf { it.isNotBlank() }?.let { bridgeJs ->
                            created.evaluateJavascript(bridgeJs, null)
                        }
                        // A parked page was loaded before this session, so
                        // its document-start script is the old one; evaluate
                        // the current runtime now so a just-installed or
                        // updated extension takes effect immediately.
                        spec.extensionScript?.takeIf { it.isNotBlank() }?.let { extJs ->
                            created.evaluateJavascript(extJs, null)
                        }
                        committedAuthority = Uri.parse(restoredUrl).encodedAuthority
                        revealCommittedSession(spec.switchSeq, spec.viewInstanceId, "")
                        AccountSessionCoordinator.emitPageCommitVisible(spec, restoredUrl)
                    }
                }
            }
            if (hasMultiProfile) {
                startNavigation()
            } else {
                LegacyCookieVault.switchToProfile(applicationContext, spec.uuid, buildVaultUrls(spec)) {
                    if (!isDestroyed && !isFinishing && ownsMainView(created, spec)) {
                        startNavigation()
                    }
                }
            }
        } catch (t: Throwable) {
            mainWebView = null
            mainWebContainer.removeAllViews()
            runCatching { wv?.destroy() }
            val detail = t.message ?: t.javaClass.simpleName
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "打开 Android WebView 会话失败: $detail",
                    "Failed to open Android WebView session: $detail",
                ),
            )
            closingFromManager = true
            finish()
            return
        }
    }

    private fun isSupportedAndroidProxyRule(rule: String): Boolean {
        if (rule.isEmpty() || rule.any { it.isWhitespace() } || rule.contains('@')) {
            return false
        }
        val lower = rule.lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("socks://") ||
            lower.startsWith("socks4://") ||
            lower.startsWith("socks5://")
    }

    private fun applyAndroidProxyIfNeeded(spec: AndroidAccountSessionSpec, onReady: () -> Unit) {
        val cleaned = spec.proxyUrl?.trim()?.trimEnd('/').orEmpty()
        val hasProxySupport = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        if (cleaned.isEmpty() && !hasProxySupport) {
            onReady()
            return
        }
        val executor = java.util.concurrent.Executor { r -> uiHandler.post(r) }
        try {
            if (cleaned.isEmpty()) {
                ProxyController.getInstance().clearProxyOverride(executor) { onReady() }
                proxyOwner = null
            } else {
                check(hasProxySupport && isSupportedAndroidProxyRule(cleaned))
                val cfg = ProxyConfig.Builder()
                    .addProxyRule(cleaned)
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                    .addBypassRule("tauri.localhost")
                    .addBypassRule("*.localhost")
                    .build()
                proxyOwner = java.lang.ref.WeakReference(this)
                ProxyController.getInstance().setProxyOverride(cfg, executor) { onReady() }
            }
        } catch (_: Throwable) {
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "Android WebView 无法应用账号代理",
                    "Android WebView could not apply the account proxy",
                ),
            )
            closeAndFinishFromManager()
        }
    }

    private fun clearAndroidProxyOverride() {
        if (proxyOwner?.get() !== this) return
        proxyOwner = null
        try {
            ProxyController.getInstance().clearProxyOverride({ it.run() }, {})
        } catch (_: Throwable) {
        }
    }

    private fun ownsMainView(view: WebView, spec: AndroidAccountSessionSpec) =
        view === mainWebView && currentSpec === spec &&
            AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createBoundAuthPopup(
        spec: AndroidAccountSessionSpec,
        resultMsg: Message,
        isUserGesture: Boolean,
    ): Boolean {
        val popup = WebView(this)
        if (supportsMultiProfile()) {
            try {
                WebViewCompat.setProfile(popup, spec.uuid)
                if (WebViewCompat.getProfile(popup).name != spec.uuid) {
                    popup.destroy()
                    return false
                }
            } catch (ignored: Throwable) {
                popup.destroy()
                return false
            }
        }

        popupInputEnabled = false
        popup.visibility = View.INVISIBLE
        popup.isFocusable = false
        popup.isFocusableInTouchMode = false
        popup.setOnTouchListener { _, _ -> !popupInputEnabled }

        popupAuthFlow = false
        popupUserGesture = isUserGesture
        configureAccountWebView(
            wv = popup,
            spec = spec,
            // OAuth providers open child windows from inside the popup
            // (account chooser, consent, 2FA); allow that and route the
            // child through routeExtraWindow.
            supportMultipleWindows = true,
            applyInitialSettings = true,
            isPopup = true,
        )

        popup.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                observeConnectRequest(request)
                return null
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (!request.isForMainFrame) {
                    val subUri = request.url
                    if (subUri != null && connectIntentArmed(spec) &&
                        AccountSessionCoordinator.isExternalAuthUrl(subUri)
                    ) {
                        return openExternalAuthTab(
                            spec, subUri, isPopup = true)
                    }
                    return false
                }
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return true
                }
                return decideMainFrameOverride(view, spec, request, isPopup = true)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                    view.evaluateJavascript(tzScript, null)
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                if (url == "about:blank") {
                    return
                }
                val boundOk = if (supportsMultiProfile()) {
                    runCatching { WebViewCompat.getProfile(view).name }.getOrDefault("") == spec.uuid
                } else {
                    LegacyCookieVault.activeUuid(applicationContext) == spec.uuid
                }
                val uri = Uri.parse(url)
                if (!boundOk || !uri.scheme.equals("https", ignoreCase = true)) {
                    destroyPopupWebView()
                    return
                }
                // Any https page that reached commit inside an auth popup is
                // shown (OAuth host, provider callback, or an intermediate
                // redirect host). Plain external links never get here: they
                // are handed to the system browser in
                // decideMainFrameOverride before loading.
                val host = uri.host ?: ""
                popupDomainLabel.text = AccountSessionLanguage.text("认证域名 · $host", "Sign-in domain · $host")
                popupOverlayRoot.visibility = View.VISIBLE
                view.visibility = View.VISIBLE
                view.isFocusable = true
                view.isFocusableInTouchMode = true
                popupInputEnabled = true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (view !== popupWebView) return
                snapshotLegacyVaultIfNeeded(spec, url)
                flushAccountCookies(view)
                warnIfGoogleBlockedWebView(view, url)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === popupWebView) destroyPopupWebView()
                return true
            }
        }

        popup.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                if (resultMsg == null || view !== popupWebView) return false
                return routeExtraWindow(spec, resultMsg)
            }

            override fun onCloseWindow(window: WebView?) {
                if (window === popupWebView) destroyPopupWebView()
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                if (webView !== popupWebView) {
                    filePathCallback.onReceiveValue(null)
                    return true
                }
                cancelPendingFileChooser()
                pendingFilePathCallback = filePathCallback
                val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val primaryIntent = runCatching {
                    fileChooserParams?.createIntent()?.apply {
                        if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }.getOrNull()
                if (primaryIntent != null && runCatching { fileChooserLauncher.launch(primaryIntent) }.isSuccess) {
                    return true
                }
                val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                if (runCatching { fileChooserLauncher.launch(fallbackIntent) }.isSuccess) {
                    return true
                }
                cancelPendingFileChooser()
                return false
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                uiHandler.post { handleWebPermissionRequest(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermissionRequest === request) {
                    pendingWebPermissionRequest = null
                    pendingWebPermissionAllowedResources = null
                }
            }
        }

        popupWebView = popup
        popupDomainLabel.text = ""
        popupOverlayRoot.visibility = View.GONE
        popupWebContainer.removeAllViews()
        popupWebContainer.addView(
            popup,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val transport = resultMsg.obj as? WebView.WebViewTransport ?: run {
            destroyPopupWebView()
            return false
        }
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
    }

    // Show an OAuth/external page that the main frame was redirected to,
    // without treating it as the committed account page. Needed when sign-in
    // or a connector Connect flow leaves the provider hosts before (or
    // after) the account page itself has been revealed.
    private fun revealAuthPageLocally(
        view: WebView,
        @Suppress("UNUSED_PARAMETER") host: String,
    ) {
        loadingView.visibility = View.GONE
        view.visibility = View.VISIBLE
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        mainInputEnabled = true
    }

    fun revealCommittedSession(
        switchSeq: Long,
        viewInstanceId: Long,
        // Kept for the coordinator call contract; the toolbar no longer
        // shows an account title.
        @Suppress("UNUSED_PARAMETER") title: String,
    ) {
        val spec = currentSpec ?: return
        if (spec.switchSeq != switchSeq || spec.viewInstanceId != viewInstanceId) {
            return
        }
        val wv = mainWebView ?: return
        loadingView.visibility = View.GONE
        wv.visibility = View.VISIBLE
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        mainInputEnabled = true
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) startIdentityProbeLoop(spec)
    }

    private fun stopIdentityProbeLoop() {
        identityProbeRunnable?.let { uiHandler.removeCallbacks(it) }
        identityProbeRunnable = null
        probeAwaitingConfirm = false
    }

    private data class ProbeData(
        val auth: Boolean,
        val loggedOut: Boolean,
        val typed: String,
        val email: String,
        val emailSource: String,
        val avatar: String,
        val quotaText: String,
        val quotaPct: Int?,
        val quotaDetailJson: String,
    )

    private fun buildProbeScript(spec: AndroidAccountSessionSpec): String {
        val isCustom = spec.providerId != "muse" && spec.providerId != "hark"
        if (!isCustom) return IDENTITY_PROBE_SCRIPT
        val customHost = runCatching { Uri.parse(spec.entryUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        return "window.__maamIsCustom = true; window.__maamCustomHost = ${JSONObject.quote(customHost)};\n$IDENTITY_PROBE_SCRIPT"
    }

    private fun startIdentityProbeLoop(spec: AndroidAccountSessionSpec) {
        stopIdentityProbeLoop()
        val probeScript = buildProbeScript(spec)
        var consecutiveLoggedOut = 0
        var loggedOutReported = false
        val task = object : Runnable {
            override fun run() {
                if (!AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    stopIdentityProbeLoop()
                    return
                }
                val popup = popupWebView
                popup?.evaluateJavascript(probeScript) { raw ->
                    if (identityProbeRunnable !== this || popup !== popupWebView ||
                        !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) return@evaluateJavascript
                    parseProbeOutput(raw)?.let { parsed ->
                        if (parsed.typed.isNotEmpty()) {
                            capturedIdentityHint = parsed.typed
                        }
                    }
                }
                mainWebView?.evaluateJavascript(probeScript) { raw ->
                    if (identityProbeRunnable !== this ||
                        !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) return@evaluateJavascript
                    val parsed = parseProbeOutput(raw)
                    if (parsed != null) {
                        if (parsed.typed.isNotEmpty()) {
                            capturedIdentityHint = parsed.typed
                        }
                        if (parsed.auth) {
                            if (parsed.email.contains("@") &&
                                currentSpec?.uuid == spec.uuid
                            ) {
                                lastKnownAccountEmail = parsed.email.trim()
                                lastKnownAccountEmailUuid = spec.uuid
                                lastKnownAccountEmailSource =
                                    parsed.emailSource
                            }
                            consecutiveLoggedOut = 0
                            probeAwaitingConfirm = false
                            loggedOutReported = false
                            val resolved = parsed.email.ifEmpty { capturedIdentityHint.orEmpty() }
                            AccountSessionCoordinator.emitIdentityDetected(
                                spec,
                                resolved,
                                parsed.avatar.ifEmpty { null },
                                parsed.quotaText.ifEmpty { null },
                                parsed.quotaPct,
                                parsed.quotaDetailJson.ifEmpty { null },
                            )
                        } else if (parsed.loggedOut) {
                            consecutiveLoggedOut += 1
                            if (consecutiveLoggedOut == 1) {
                                probeAwaitingConfirm = true
                                uiHandler.removeCallbacks(this)
                                uiHandler.postDelayed(this, 350L)
                            } else if (consecutiveLoggedOut >= 2 && !loggedOutReported) {
                                probeAwaitingConfirm = false
                                loggedOutReported = true
                                AccountSessionCoordinator.emitSessionLoggedOut(spec)
                            } else {
                                probeAwaitingConfirm = false
                            }
                        } else {
                            consecutiveLoggedOut = 0
                            probeAwaitingConfirm = false
                        }
                    }
                }
                uiHandler.postDelayed(this, 4500L)
            }
        }
        identityProbeRunnable = task
        uiHandler.postDelayed(task, 250L)
    }

    private fun parseProbeOutput(raw: String?): ProbeData? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val decoded = org.json.JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(decoded)
            val pctRaw = obj.optInt("quotaPct", -1)
            ProbeData(
                auth = obj.optBoolean("auth", false),
                loggedOut = obj.optBoolean("loggedOut", false),
                typed = obj.optString("typed", ""),
                email = obj.optString("email", ""),
                emailSource = obj.optString("emailSource", ""),
                avatar = obj.optString("avatar", ""),
                quotaText = obj.optString("quotaText", ""),
                quotaPct = if (pctRaw in 0..100) pctRaw else null,
                quotaDetailJson = obj.optString("quotaDetail", ""),
            )
        } catch (ignored: Throwable) {
            null
        }
    }

    fun closeAndFinishFromManager(keepPage: Boolean = false) {
        closingFromManager = true
        releaseSessionViews(keepPage)
        clearAndroidProxyOverride()
        if (!isFinishing) {
            finish()
        }
    }

    private fun returnToAccountList() {
        val spec = currentSpec
        closingFromManager = true
        releaseSessionViews(keepPage = true)
        clearAndroidProxyOverride()
        if (spec != null) {
            AccountSessionCoordinator.emitActivityClosed(spec.switchSeq, spec.viewInstanceId)
        }
        finish()
    }

    private fun cancelPendingFileChooser() {
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
    }

    private fun cancelPendingWebPermissionRequest() {
        pendingWebPermissionRequest?.let { req ->
            runCatching { req.deny() }
        }
        pendingWebPermissionRequest = null
        pendingWebPermissionAllowedResources = null
    }

    private fun hideFullscreenCustomView() {
        val view = customView ?: return
        val cb = customViewCallback
        customView = null
        customViewCallback = null
        fullscreenContainer.removeView(view)
        fullscreenContainer.visibility = View.GONE
        runCatching { cb?.onCustomViewHidden() }
    }

    private fun destroyPopupWebView() {
        val popup = popupWebView
        popupWebView = null
        popupInputEnabled = false
        popupAuthFlow = false
        popupUserGesture = false
        popupOverlayRoot.visibility = View.GONE
        popupDomainLabel.text = ""
        popupWebContainer.removeAllViews()
        if (popup != null) {
            // Persist whatever the auth flow set (provider callback cookies,
            // third-party session) into this account's profile/vault before
            // the popup goes away, then nudge the opener page so connector
            // status polling that waits for focus/visibility re-checks.
            snapshotLegacyVaultIfNeeded(currentSpec, popup.url)
            flushAccountCookies(popup)
            popup.setDownloadListener(null)
            popup.removeJavascriptInterface(ANDROID_DOWNLOAD_BRIDGE_NAME)
            popup.removeJavascriptInterface("__maamConnectIntent")
            popup.destroy()
            mainWebView?.evaluateJavascript(
                "try{window.dispatchEvent(new Event('focus'));" +
                    "document.dispatchEvent(new Event('visibilitychange'));}catch(_){}",
                null,
            )
        }
    }

    private fun releaseSessionViews(keepPage: Boolean = false) {
        val spec = currentSpec
        val view = mainWebView
        snapshotLegacyVaultIfNeeded(spec, view?.url)
        val retain = keepPage && supportsMultiProfile() && spec?.proxyUrl.isNullOrBlank() && mainInputEnabled &&
            popupWebView == null && committedAuthority != null &&
            view?.url?.let(Uri::parse)?.encodedAuthority == committedAuthority
        activeSessionGeneration.incrementAndGet()
        cancelAllBlobTransfers()
        mainWebView = null
        currentSpec = null
        committedAuthority = null
        stopIdentityProbeLoop()
        cancelConnectorVerification()
        externalAuthDialog?.dismiss()
        externalAuthDialog = null
        cancelPendingFileChooser()
        cancelPendingWebPermissionRequest()
        hideFullscreenCustomView()
        capturedIdentityHint = null
        lastKnownAccountEmail = null
        lastKnownAccountEmailUuid = null
        lastKnownAccountEmailSource = ""
        connectIntentAtMs = 0L
        connectIntentLabel = ""
        connectIntentSource = ""
        connectIntentSpecUuid = ""
        lastConnectorSlug = ""
        lastConnectorLabel = ""
        lastConnectorReturnUrl = ""
        lastConnectorVerifyState = ""
        lastConnectorSpecUuid = ""
        bannerKind = ""
        mainInputEnabled = false
        if (view != null) {
            // Drop content contexts/ports; hidden extension
            // backgrounds keep running while the process lives.
            ExtensionRuntimeManager.unregisterWebView(view)
        }
        extensionPanel.dismissAll()
        extensionToggleTimeout?.let { uiHandler.removeCallbacks(it) }
        extensionToggleTimeout = null
        destroyPopupWebView()
        mainWebContainer.removeAllViews()
        if (view == null) return
        view.setDownloadListener(null)
        view.removeJavascriptInterface(ANDROID_DOWNLOAD_BRIDGE_NAME)
        view.removeJavascriptInterface("__diehaoDesktop")
        view.removeJavascriptInterface("__maamExtNative")
        view.removeJavascriptInterface("__maamConnectIntent")
        if (retain && spec != null) {
            view.visibility = View.INVISIBLE
            view.clearFocus()
            view.setOnTouchListener(null)
            view.webChromeClient = null
            RecentAccountPages.park(view, spec)
        } else {
            view.destroy()
        }
    }

    /** Replace the document-start extension runtime handler for a WebView. */
    private fun installExtensionScriptHandler(wv: WebView, script: String?) {
        synchronized(extensionScriptHandlers) {
            extensionScriptHandlers.remove(wv)?.let { handler ->
                runCatching { handler.remove() }
            }
            val extScript = script?.takeIf { it.isNotBlank() }
            if (extScript != null &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
            ) {
                runCatching {
                    extensionScriptHandlers[wv] =
                        WebViewCompat.addDocumentStartJavaScript(wv, extScript, setOf("*"))
                }
            }
        }
    }

    private fun updateExtensionsButton() {
        if (!::extensionsBtn.isInitialized) return
        val active = extensionPanel.enabledCount()
        extensionsBtn.text = if (active > 0) "$active" else ""
        extensionsBtn.contentDescription = AccountSessionLanguage.textIdEn(
            "Ekstensi browser, $active aktif",
            "Browser extensions, $active active",
        )
    }

    /**
     * Puzzle-panel toggle: write the enabled flag into the same meta.json
     * the manager UI uses (so it survives even if the Rust round-trip is
     * lost), then ask Rust to rebuild the runtime and push it back.
     * applyExtensionUpdate re-registers the document-start script and
     * reloads the account page, so enabling injects the content script
     * and disabling actually removes its JS/CSS from the page.
     */
    private fun handleExtensionToggle(ext: PanelExtension, enabled: Boolean) {
        val spec = currentSpec ?: return
        updateExtensionsButton()
        val root = spec.extensionsRoot
        if (!root.isNullOrEmpty()) {
            try {
                val metaFile = java.io.File(
                    java.io.File(root, ext.id),
                    "meta.json",
                )
                if (metaFile.isFile) {
                    val meta = JSONObject(metaFile.readText(Charsets.UTF_8))
                    meta.put("enabled", enabled)
                    metaFile.writeText(meta.toString(2), Charsets.UTF_8)
                }
            } catch (_: Exception) {
                // Rust writes the same flag when it handles the event.
            }
        }
        AccountSessionCoordinator.emitExtensionToggleRequested(spec, ext.id, enabled)
        extensionToggleTimeout?.let { uiHandler.removeCallbacks(it) }
        val timeout = Runnable {
            extensionToggleTimeout = null
            Toast.makeText(
                this,
                AccountSessionLanguage.textIdEn(
                    "Pengaturan ekstensi tersimpan; tutup dan buka lagi akun agar berlaku di halaman ini.",
                    "Extension setting saved; close and reopen this account for it to apply on this page.",
                ),
                Toast.LENGTH_LONG,
            ).show()
        }
        extensionToggleTimeout = timeout
        uiHandler.postDelayed(timeout, 6000L)
    }

    /**
     * Rust pushed the rebuilt runtime + panel list after a toggle.
     * Called from the plugin's updateExtensions command on the UI thread.
     */
    fun applyExtensionUpdate(extensionScript: String?, extensionPanelJson: String) {
        if (isFinishing || isDestroyed) return
        extensionToggleTimeout?.let { uiHandler.removeCallbacks(it) }
        extensionToggleTimeout = null
        currentExtensionScript = extensionScript
        extensionPanel.updateData(extensionPanelJson)
        updateExtensionsButton()
        val main = mainWebView ?: return
        installExtensionScriptHandler(main, extensionScript)
        Toast.makeText(
            this,
            AccountSessionLanguage.textIdEn(
                "Ekstensi diperbarui, halaman akun dimuat ulang",
                "Extensions updated, account page reloading",
            ),
            Toast.LENGTH_SHORT,
        ).show()
        if (!main.url.isNullOrBlank()) {
            main.reload()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureAccountWebView(
        wv: WebView,
        spec: AndroidAccountSessionSpec,
        supportMultipleWindows: Boolean,
        applyInitialSettings: Boolean,
        isPopup: Boolean,
    ) {
        runCatching {
            val cm = if (supportsMultiProfile()) {
                WebViewCompat.getProfile(wv).cookieManager
            } else {
                android.webkit.CookieManager.getInstance()
            }
            cm.setAcceptCookie(true)
            // OAuth consent/callback hops set cookies cross-site (provider
            // <-> accounts.google.com / github.com); without third-party
            // cookies the flow loops back to sign-in. Cookies stay inside
            // this account's WebView profile (or legacy vault).
            cm.setAcceptThirdPartyCookies(wv, true)
        }
        // Always (re)apply window/UA settings, including for a cached
        // WebView reused from RecentAccountPages.
        wv.settings.apply {
            setSupportMultipleWindows(supportMultipleWindows)
            // Connect buttons often window.open() after an async fetch of
            // the authorization URL; with this off Android drops the popup
            // and the page reports a blocked popup / dead button.
            javaScriptCanOpenWindowsAutomatically = true
            val cleanUa = sanitizeAndroidUserAgent(userAgentString)
            if (cleanUa != userAgentString) {
                userAgentString = cleanUa
            }
        }
        if (applyInitialSettings) {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            if (!isPopup && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        wv,
                        QUOTA_HOOK_INIT_SCRIPT,
                        setOf(
                            "https://muse.ai",
                            "https://*.muse.ai",
                            "https://app.hark.com",
                            "https://*.hark.com",
                            "https://cue.im",
                            "https://*.cue.im",
                            "https://manus.im",
                            "https://*.manus.im",
                        ),
                    )
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(wv, BLOB_DOWNLOAD_INIT_SCRIPT, setOf("*"))
                }
            }
            spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(
                            wv,
                            tzScript,
                            setOf("*"),
                        )
                    }
                }
            }
        }
        // Browser-extension runtime at document start, so content scripts
        // with run_at=document_start really run before page scripts.
        // Re-registered on every bind (cached/parked views included) after
        // removing the previous handler. Origin rules "*" because match
        // patterns are enforced inside the runtime itself.
        installExtensionScriptHandler(
            wv,
            if (isPopup) spec.extensionScript else currentExtensionScript ?: spec.extensionScript,
        )
        wv.addJavascriptInterface(blobBridge, ANDROID_DOWNLOAD_BRIDGE_NAME)
        wv.addJavascriptInterface(connectIntentBridge, "__maamConnectIntent")
        if (WebViewFeature.isFeatureSupported(
                WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    wv, CONNECT_INTENT_SCRIPT, setOf("*"))
            }
        }
        if (!isPopup) {
            wv.addJavascriptInterface(desktopBridge, "__diehaoDesktop")
            // Content-script broker bridge. The content runtime
            // captures and deletes it at document start; the broker
            // validates extension/context/type on every envelope.
            wv.addJavascriptInterface(
                ExtensionRuntimeManager.contentBridge(
                    wv, extensionHostActions),
                "__maamExtNative",
            )
            ExtensionRuntimeManager.registerAccount(
                wv, extensionHostActions)
            ExtensionRuntimeManager.attachBackgrounds(this)
        }
        wv.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownloadRequest(wv, spec, url, userAgent, contentDisposition, mimeType, isPopup)
        })
    }

    private fun handleWebPermissionRequest(request: PermissionRequest) {
        val spec = currentSpec
        if (spec == null || isFinishing || isDestroyed) {
            runCatching { request.deny() }
            return
        }
        val originTrusted = AccountSessionCoordinator.hostMatchesAllowed(request.origin, spec.allowedHosts)
        val requested = request.resources ?: emptyArray()
        val targetResources = ArrayList<String>()
        for (res in requested) {
            when (res) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> targetResources.add(res)
                PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    if (originTrusted) targetResources.add(res)
                }
            }
        }
        if (targetResources.isEmpty()) {
            runCatching { request.deny() }
            return
        }
        val missingPerms = ArrayList<String>()
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.CAMERA)
        }
        if (missingPerms.isEmpty()) {
            runCatching { request.grant(targetResources.toTypedArray()) }
                .onFailure { runCatching { request.deny() } }
            return
        }
        cancelPendingWebPermissionRequest()
        pendingWebPermissionRequest = request
        pendingWebPermissionAllowedResources = targetResources.toTypedArray()
        mediaPermissionLauncher.launch(missingPerms.toTypedArray())
    }

    // Google may still refuse OAuth inside a WebView (disallowed_useragent)
    // despite the cleaned UA; that is Google policy and the officially
    // supported route is a Custom Tab / system browser. Surface that
    // plainly instead of leaving the user on Google's error page.
    private fun warnIfGoogleBlockedWebView(view: WebView, url: String?) {
        val uri = url?.let(Uri::parse) ?: return
        if (!AccountSessionCoordinator.isGoogleOAuthHost(uri)) return
        view.evaluateJavascript(
            "(()=>{const t=(document.body&&document.body.innerText)||'';" +
                "return /disallowed_useragent|browser or app may not be secure/i.test(t);})()",
        ) { raw ->
            if (raw == "true" && !isFinishing && !isDestroyed) {
                diag("google-disallowed-useragent host=" + (uri.host ?: ""))
                // Honest: Google refuses WebView OAuth. Do not replay
                // this possibly one-time URL; send the user back to
                // tap Connect again and choose the phone browser.
                AlertDialog.Builder(this)
                    .setTitle(AccountSessionLanguage.textIdEn(
                        "Google menolak WebView",
                        "Google refused the WebView"))
                    .setMessage(AccountSessionLanguage.textIdEn(
                        "Google menolak login di WebView aplikasi (disallowed_useragent). Link ini mungkin sekali pakai, jadi tidak dibuka ulang diam-diam. Tutup popup, ketuk Connect lagi, lalu pilih Browser HP.",
                        "Google refused sign-in inside the app WebView (disallowed_useragent). This link may be one-time, so it is not replayed silently. Close the popup, tap Connect again, then choose Phone browser.",
                    ))
                    .setPositiveButton(AccountSessionLanguage.textIdEn(
                        "Tutup popup", "Close popup")) { _, _ ->
                        if (popupWebView != null) destroyPopupWebView()
                    }
                    .setNegativeButton(AccountSessionLanguage.textIdEn(
                        "Detail diagnostik", "Diagnostic details")) { _, _ ->
                        showConnectorDiagnostics()
                    }
                    .show()
            }
        }
    }

    private fun openExternalBrowser(uri: Uri): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        return try {
            startActivity(intent)
            true
        } catch (t: ActivityNotFoundException) {
            diag(
                "open-external-failed host=" + (uri.host ?: "") +
                    " error=" + t.javaClass.simpleName)
            showDownloadStatus(
                AccountSessionLanguage.text(
                    "Tidak ada browser untuk membuka link ini",
                    "No browser available to open this link",
                ),
                canOpen = false, showDir = false, isError = true, autoHide = true,
            )
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Whether this navigation is a user-triggered connect/OAuth flow that
     * belongs in the phone browser (where the saved Google/GitHub accounts
     * are), not in the account WebView.
     *
     * - The connector-connect entry URL always qualifies, even without a
     *   gesture: connect buttons commonly fetch it async, then window.open.
     * - A strong OAuth URL qualifies on a real user gesture (tap in the
     *   main frame, or a gesture popup), from a connectors/vault/settings
     *   page (async connect, gesture token expired), or as a redirect hop
     *   immediately after a Connect tap on an allowed host.
     * - A gesture-less OAuth popup from anywhere else stays in-app: it may
     *   rely on window.opener/postMessage and this profile's cookie jar,
     *   and auto-opening the browser for popunders would be unsafe.
     */
    private fun isUserTriggeredExternalAuth(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        uri: Uri,
        request: WebResourceRequest?,
        isPopup: Boolean,
    ): Boolean {
        if (!AccountSessionCoordinator.isExternalAuthUrl(uri)) return false
        if (AccountSessionCoordinator.isConnectorConnectUrl(uri)) return true
        // A Connect tap (or observed connect POST) within 30s arms
        // external routing from any page, including chat cards whose
        // async window.open lost its gesture token.
        if (connectIntentArmed(spec)) return true
        // Primary sign-in to the provider itself must stay in-app: its
        // session cookie has to land in this account's WebView profile,
        // unlike a connector connection which is stored server-side.
        val originPath = (if (isPopup) mainWebView?.url else view.url)
            ?.let { runCatching { Uri.parse(it).path }.getOrNull() }
            ?.lowercase().orEmpty()
        val originIsProviderLogin = originPath.contains("/login") ||
            originPath.contains("/signin") || originPath.contains("/sign-in") ||
            originPath.contains("/auth/")
        if (originIsProviderLogin &&
            !AccountSessionCoordinator.pageHintsConnectFlow(
                if (isPopup) mainWebView?.url else view.url,
            )
        ) {
            return false
        }
        if (request != null && request.hasGesture() && !request.isRedirect) {
            return true
        }
        if (isPopup && popupUserGesture) return true
        val originPage = if (isPopup) mainWebView?.url else view.url
        if (AccountSessionCoordinator.pageHintsConnectFlow(originPage)) {
            return true
        }
        if (!isPopup && request != null && request.isRedirect &&
            lastMainGestureOnAllowedHost &&
            System.currentTimeMillis() - lastMainGestureAtMs in 1..15_000L
        ) {
            return true
        }
        return false
    }

    /**
     * Trusted email for this exact account, or null when not yet
     * detected. Only API/data-email probe evidence bound to this
     * uuid counts; typed input, chat text, and account alias are
     * never presented as the account email.
     */
    private fun trustedAccountEmail(
        spec: AndroidAccountSessionSpec,
    ): String? =
        lastKnownAccountEmail?.takeIf {
            it.contains("@") && lastKnownAccountEmailUuid == spec.uuid
        }

    private fun accountIdentityForDialog(spec: AndroidAccountSessionSpec): String =
        trustedAccountEmail(spec) ?: ""

    /**
     * Entry point for a user-triggered connect/OAuth navigation.
     *
     * Connector connect flows first show a same-account confirmation:
     * the server binds the finished connection to the Muse account
     * signed in inside the phone browser / native app that opens the
     * connect URL, not automatically to this WebView account. If the
     * phone browser holds a different Muse account, the connector
     * lands there and this account stays unconnected — the exact
     * failure seen on device. The dialog names this account and the
     * one manual step that decides it. Plain OAuth hops that are not
     * connector flows (chat links, primary sign-in) skip the dialog
     * and launch exactly as before.
     *
     * Returns true when the navigation is consumed (dialog shown or
     * browser launched); false lets the caller load the flow in-app.
     */
    private fun openExternalAuthTab(
        spec: AndroidAccountSessionSpec,
        uri: Uri,
        isPopup: Boolean,
    ): Boolean {
        val slug = AccountSessionCoordinator.connectorSlugFor(uri)
        val originPath = mainWebView?.url
            ?.let { runCatching { Uri.parse(it).path }.getOrNull() }
            ?.lowercase().orEmpty()
        val originIsProviderLogin = originPath.contains("/login") ||
            originPath.contains("/signin") || originPath.contains("/sign-in") ||
            originPath.contains("/auth/")
        val needsConfirm = !originIsProviderLogin && (
            AccountSessionCoordinator.isConnectorConnectUrl(uri) ||
                (slug.isNotEmpty() &&
                    (connectIntentArmed(spec) ||
                        AccountSessionCoordinator.pageHintsConnectFlow(
                            mainWebView?.url)))
            )
        if (!needsConfirm) {
            return launchExternalAuthTab(spec, uri, isPopup, slug)
        }
        if (isFinishing || isDestroyed) return false
        if (externalAuthDialog?.isShowing == true) {
            // Duplicate navigation for the same Connect tap while the
            // confirmation is already up; swallow it.
            return true
        }
        val label = AccountSessionCoordinator.connectorLabelFor(slug)
            .ifEmpty { AccountSessionLanguage.textIdEn("Konektor", "Connector") }
        val email = trustedAccountEmail(spec)
        val identityLine = if (email != null) {
            AccountSessionLanguage.textIdEn(
                "Akun tujuan di Multi Muse: $email",
                "Target account in Multi Muse: $email",
            )
        } else {
            AccountSessionLanguage.textIdEn(
                "Email akun ini belum terdeteksi. Cek emailnya di menu akun/profil halaman Muse ini sebelum lanjut — jangan tebak dari teks chat.",
                "This account's email has not been detected yet. Check it in the account/profile menu on this Muse page before continuing — do not guess it from chat text.",
            )
        }
        val sameEmail = email ?: AccountSessionLanguage.textIdEn(
            "email akun yang sedang terbuka ini (cek di menu akun/profil)",
            "the email of this open account (check the account/profile menu)",
        )
        val isGoogle = slug.startsWith("google") || slug == "gmail" ||
            (uri.host ?: "").contains("google")
        val message = AccountSessionLanguage.textIdEn(
            "Connector terhubung ke akun Muse yang login di browser HP / aplikasi yang membuka halaman connect — bukan otomatis ke akun ini.\n\n" +
                "$identityLine\n\n" +
                "Browser HP (disarankan" +
                (if (isGoogle) ", wajib untuk Google" else "") +
                "): pastikan login Muse dengan $sameEmail, lalu pilih akun Google / email yang sama saat diminta.\n\n" +
                "Di aplikasi ini: connect berjalan di profil akun ini, jadi binding-nya pasti ke akun ini" +
                (if (isGoogle) ", tapi Google bisa menolak login di WebView (disallowed_useragent)" else "") +
                ".",
            "The connector attaches to the Muse account signed in inside the phone browser / app that opens the connect page — not automatically to this account.\n\n" +
                "$identityLine\n\n" +
                "Phone browser (recommended" +
                (if (isGoogle) ", required for Google" else "") +
                "): make sure Muse there uses $sameEmail, then pick the same Google account / email when asked.\n\n" +
                "In this app: the connect flow runs in this account's profile, so binding is certain" +
                (if (isGoogle) ", but Google may refuse WebView sign-in (disallowed_useragent)" else "") +
                ".",
        )
        diag(
            "dialog slug=$slug host=" + (uri.host ?: "") + " path=" +
                pathTemplate(uri.path.orEmpty()) +
                " intentSource=$connectIntentSource intentAgeMs=" +
                (System.currentTimeMillis() - connectIntentAtMs) +
                " identity=" + (email?.let { maskEmail(it) } ?: "unknown") +
                " identitySource=" +
                lastKnownAccountEmailSource.ifEmpty { "none" })
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        container.addView(TextView(this).apply {
            text = message
            textSize = 14f
        })
        var dialogRef: AlertDialog? = null
        fun choiceButton(text: String, action: () -> Unit): Button =
            Button(this).apply {
                this.text = text
                isAllCaps = false
                minHeight = dp(48)
                minimumHeight = dp(48)
                setOnClickListener {
                    dialogRef?.dismiss()
                    externalAuthDialog = null
                    action()
                }
            }
        container.addView(choiceButton(
            AccountSessionLanguage.textIdEn(
                "Browser HP (disarankan)", "Phone browser (recommended)"),
        ) {
            diag("dialog-choice=browser slug=$slug")
            if (currentSpec !== spec || isFinishing || isDestroyed) {
                return@choiceButton
            }
            if (!launchExternalAuthTab(spec, uri, isPopup, slug)) {
                diag("launch-failed slug=$slug fallback=in-app-offered")
                showConnectorStatus(
                    AccountSessionLanguage.textIdEn(
                        "Tidak ada browser HP yang bisa membuka connect. Coba lagi dan pilih Di aplikasi ini, atau Salin link.",
                        "No phone browser could open the connect page. Try again and choose In this app, or Copy link.",
                    ),
                    isError = true, showRetry = true, autoHide = false,
                )
                lastConnectorSlug = slug
                lastConnectorLabel = label
                lastConnectorReturnUrl = mainWebView?.url ?: spec.entryUrl
                lastConnectorVerifyState = "manual"
                lastConnectorSpecUuid = spec.uuid
            }
        })
        container.addView(choiceButton(
            AccountSessionLanguage.textIdEn(
                "Di aplikasi ini", "In this app"),
        ) {
            diag("dialog-choice=in-app slug=$slug")
            if (currentSpec !== spec || isFinishing || isDestroyed) {
                return@choiceButton
            }
            lastConnectorSlug = slug
            lastConnectorLabel = label
            lastConnectorReturnUrl = mainWebView?.url ?: spec.entryUrl
            lastConnectorVerifyState = "unknown"
            lastConnectorSpecUuid = spec.uuid
            val target = if (isPopup && popupWebView != null) {
                popupAuthFlow = true
                popupWebView
            } else {
                mainWebView
            }
            target?.loadUrl(uri.toString())
            showConnectorStatus(
                AccountSessionLanguage.textIdEn(
                    "Connect $label di aplikasi ini (profil akun ini). Setelah selesai, ketuk Cek status.",
                    "Connecting $label in this app (this account's profile). When done, tap Check status.",
                ),
                isError = false, showRetry = false, autoHide = false,
            )
        })
        container.addView(choiceButton(
            AccountSessionLanguage.textIdEn(
                "Salin link connect", "Copy connect link"),
        ) {
            diag("dialog-choice=copy-link slug=$slug")
            val clipboard = getSystemService(
                android.content.Context.CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            clipboard?.setPrimaryClip(
                android.content.ClipData.newPlainText(
                    "connect-link", uri.toString()))
            if (isPopup) destroyPopupWebView()
            showConnectorStatus(
                AccountSessionLanguage.textIdEn(
                    "Link connect $label disalin. Buka di browser HP yang login Muse dengan $sameEmail.",
                    "$label connect link copied. Open it in the phone browser signed in to Muse as $sameEmail.",
                ),
                isError = false, showRetry = false, autoHide = true,
            )
        })
        container.addView(choiceButton(
            AccountSessionLanguage.textIdEn(
                "Detail diagnostik", "Diagnostic details"),
        ) {
            diag("dialog-choice=diagnostics slug=$slug")
            showConnectorDiagnostics()
        })
        container.addView(choiceButton(
            AccountSessionLanguage.textIdEn("Batal", "Cancel"),
        ) {
            diag("dialog-choice=cancel slug=$slug")
            cancelConnectorAttempt(spec, slug, label, isPopup)
        })
        val scroll = android.widget.ScrollView(this).apply {
            addView(container)
        }
        val dialog = try {
            AlertDialog.Builder(this)
                .setTitle(
                    AccountSessionLanguage.textIdEn(
                        "Hubungkan $label?", "Connect $label?"))
                .setView(scroll)
                .setOnCancelListener {
                    // Back button = cancel, same as Batal.
                    externalAuthDialog = null
                    diag("dialog-choice=cancel-back slug=$slug")
                    cancelConnectorAttempt(spec, slug, label, isPopup)
                }
                .create()
        } catch (t: Throwable) {
            diag("dialog-show-failed slug=$slug error=" +
                t.javaClass.simpleName)
            return false
        }
        dialogRef = dialog
        externalAuthDialog = dialog
        try {
            dialog.show()
        } catch (t: Throwable) {
            externalAuthDialog = null
            diag("dialog-show-failed slug=$slug error=" +
                t.javaClass.simpleName)
            return false
        }
        return true
    }

    private fun cancelConnectorAttempt(
        spec: AndroidAccountSessionSpec,
        slug: String,
        label: String,
        isPopup: Boolean,
    ) {
        if (isPopup) destroyPopupWebView()
        // Cancel ends this attempt's pending return (only its own
        // account/slug), so a later resume does not verify a flow
        // the user abandoned.
        if (pendingExternalAuth?.uuid == spec.uuid &&
            (slug.isEmpty() ||
                pendingExternalAuth?.connectorSlug == slug)
        ) {
            pendingExternalAuth = null
            externalAuthLeftApp = false
            AccountSessionCoordinator.clearPendingExternalAuth(
                applicationContext, spec.uuid)
        }
        showConnectorStatus(
            AccountSessionLanguage.textIdEn(
                "Connect $label dibatalkan — belum ada yang terhubung.",
                "Connect $label cancelled — nothing was connected.",
            ),
            isError = false, showRetry = false, autoHide = true,
        )
    }

    /**
     * Open a connect/OAuth URL in the provider's native app when it
     * claims the URL, else a Custom Tab (system browser, with the
     * phone's saved accounts), and arm refresh-on-return for this
     * account. Falls back to a plain ACTION_VIEW browser intent.
     * Returns false when no browser could take it, so the caller lets
     * the WebView load the flow in-app instead of swallowing it. The
     * account session, cookies and page are left exactly as they are;
     * no phone-browser cookie or credential is read or copied.
     */
    private fun launchExternalAuthTab(
        spec: AndroidAccountSessionSpec,
        uri: Uri,
        isPopup: Boolean,
        connectorSlug: String,
    ): Boolean {
        cancelConnectorVerification()
        val mainUrl = mainWebView?.url
        val returnUrl = if (!mainUrl.isNullOrBlank() &&
            AccountSessionCoordinator.hostMatchesAllowed(
                Uri.parse(mainUrl),
                spec.allowedHosts,
            )
        ) {
            mainUrl
        } else {
            spec.entryUrl
        }
        val label = AccountSessionCoordinator.connectorLabelFor(connectorSlug)
        val pending = AccountSessionCoordinator.PendingExternalAuth(
            uuid = spec.uuid,
            returnUrl = returnUrl,
            authHost = uri.host.orEmpty(),
            launchedAtMs = System.currentTimeMillis(),
            connectorSlug = connectorSlug,
            connectorLabel = label,
        )
        pendingExternalAuth = pending
        externalAuthLeftApp = false
        AccountSessionCoordinator.savePendingExternalAuth(applicationContext, pending)
        if (connectorSlug.isNotEmpty()) {
            lastConnectorSlug = connectorSlug
            lastConnectorLabel = label
            lastConnectorReturnUrl = returnUrl
            lastConnectorVerifyState = ""
            lastConnectorSpecUuid = spec.uuid
        }

        // Native app first: if the provider's official app is installed
        // and claims this exact OAuth URL as an App Link (e.g. X for
        // x.com/i/oauth2/authorize), authorize there where the account
        // already lives. Refresh-on-return below is armed either way, so
        // coming back re-reads the server-side Connected status. When no
        // app claims the URL, fall through to the Custom Tab / browser.
        diag(
            "launch slug=$connectorSlug host=" + (uri.host ?: "") +
                " path=" + pathTemplate(uri.path.orEmpty()) +
                " intentSource=$connectIntentSource")
        val nativeLaunch =
            AccountSessionCoordinator.tryOpenNativeAuthApp(this, uri)
        diag("native-app " + nativeLaunch.detail)
        val nativeAppLabel = nativeLaunch.label
        if (nativeAppLabel != null) {
            lastExternalAuthLaunchAtMs = System.currentTimeMillis()
            showDownloadStatus(
                AccountSessionLanguage.textIdEn(
                    "Dibuka di aplikasi $nativeAppLabel — selesaikan otorisasi di sana, lalu kembali ke aplikasi; status konektor diperiksa otomatis",
                    "Opened in the $nativeAppLabel app — finish authorizing there, then return; connector status is checked automatically",
                ),
                canOpen = false, showDir = false, isError = false, autoHide = true,
            )
            return true
        }
        val customTabPkg = runCatching {
            CustomTabsClient.getPackageName(this, null)
        }.getOrNull()
        diag("custom-tab package=" + (customTabPkg ?: "none"))
        var launched = false
        var launchDetail = ""
        if (!customTabPkg.isNullOrBlank()) {
            try {
                val tab = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                    .setInstantAppsEnabled(false)
                    .build()
                tab.intent.`package` = customTabPkg
                tab.launchUrl(this, uri)
                launched = true
                launchDetail = "custom-tab:$customTabPkg"
            } catch (t: Throwable) {
                launchDetail = "custom-tab-failed:$customTabPkg:" +
                    t.javaClass.simpleName
            }
        }
        if (!launched) {
            // Browser-only fallback: pin to the Custom Tab browser
            // package when known, else a chooser over browsers that
            // resolve the URL — never a random non-browser app.
            launched = try {
                val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    if (!customTabPkg.isNullOrBlank()) {
                        `package` = customTabPkg
                    }
                }
                if (!customTabPkg.isNullOrBlank()) {
                    startActivity(viewIntent)
                    launchDetail = "browser-pinned:$customTabPkg"
                } else {
                    val browsers = packageManager.queryIntentActivities(
                        viewIntent, 0)
                    if (browsers.isEmpty()) {
                        throw ActivityNotFoundException("no browser")
                    }
                    startActivity(
                        Intent.createChooser(
                            viewIntent,
                            AccountSessionLanguage.textIdEn(
                                "Buka connect di browser",
                                "Open connect in a browser")))
                    launchDetail = "browser-chooser:" + browsers.size
                }
                true
            } catch (t: Throwable) {
                launchDetail += " fallback-failed:" +
                    t.javaClass.simpleName
                false
            }
        }
        diag("launch-result launched=$launched $launchDetail")
        if (launched) {
            lastExternalAuthLaunchAtMs = System.currentTimeMillis()
        }
        if (!launched) {
            pendingExternalAuth = null
            AccountSessionCoordinator.clearPendingExternalAuth(
                applicationContext, spec.uuid)
            showDownloadStatus(
                AccountSessionLanguage.textIdEn(
                    "Tidak ada browser HP untuk membuka halaman connect, dilanjutkan di aplikasi",
                    "No phone browser available for the connect page, continuing in-app",
                ),
                canOpen = false, showDir = false, isError = true, autoHide = true,
            )
            return false
        }
        // Deliberately keep the (hidden) popup alive while the browser is
        // in front: destroying it now makes window.opener see
        // popup.closed == true and treat the connect as cancelled. It is
        // destroyed on return in checkExternalAuthReturn, which is also
        // the opener's cue to re-check connector status.
        showDownloadStatus(
            AccountSessionLanguage.textIdEn(
                "Dibuka di browser HP — pastikan login Muse dengan email yang sama, selesaikan connect, lalu kembali ke aplikasi",
                "Opened in your phone browser — make sure Muse there uses the same email, finish connecting, then return to the app",
            ),
            canOpen = false, showDir = false, isError = false, autoHide = true,
        )
        return true
    }

    /**
     * Deep-link callback: the next onResume is a return from auth.
     * [connectorSlug] is the connector named by the callback URL, when
     * it carries one; it refines (never replaces with empty) the slug
     * recorded at launch.
     */
    fun markExternalAuthReturned(connectorSlug: String = "") {
        val spec = currentSpec ?: return
        if (pendingExternalAuth?.uuid != spec.uuid) {
            // Restore only this account's record; never fabricate a
            // pending return and never adopt another account's.
            pendingExternalAuth =
                AccountSessionCoordinator.loadPendingExternalAuth(
                    applicationContext, spec.uuid)
        }
        val pending = pendingExternalAuth
        if (pending == null) {
            diag(
                "return-callback slug=" +
                    connectorSlug.ifEmpty { "?" } +
                    " no-pending-for-account")
            return
        }
        if (connectorSlug.isNotEmpty() &&
            pending.connectorSlug.isEmpty()
        ) {
            val updated = pending.copy(
                connectorSlug = connectorSlug,
                connectorLabel =
                    AccountSessionCoordinator.connectorLabelFor(connectorSlug),
            )
            pendingExternalAuth = updated
            AccountSessionCoordinator.savePendingExternalAuth(
                applicationContext, updated)
        } else if (connectorSlug.isNotEmpty() &&
            pending.connectorSlug != connectorSlug
        ) {
            // Callback names a different connector: keep the launch
            // record authoritative, note the mismatch.
            diag(
                "return-callback slug-mismatch launch=" +
                    pending.connectorSlug + " callback=" + connectorSlug)
        }
        diag(
            "return slug=" +
                (pendingExternalAuth?.connectorSlug ?: "?") +
                " ageMs=" +
                (System.currentTimeMillis() - pending.launchedAtMs))
        externalAuthLeftApp = true
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            checkExternalAuthReturn()
        }
    }

    /**
     * Return from the phone browser / native app / deep-link callback.
     *
     * The provider callback (https://agent.meta.ai/... or muse.ai)
     * cannot deep-link back into this app, and the system browser's
     * cookies never enter the WebView — nor may they be copied. So on
     * return we nudge the opener page (focus/visibility/online, for
     * status pollers) and then verify the real connector status from
     * inside this account's own session: scheduled refresh+probe at
     * 0/3/8/15/30/60s, stopping as soon as Connected is actually
     * observed. Pending stays armed until then (or cancel/TTL), and
     * every resume re-triggers the check.
     * The banner reports only what was observed — never an assumed
     * success. If the main frame was left stranded on an auth host, it
     * is sent back to the recorded return URL first.
     */
    private fun checkExternalAuthReturn() {
        val spec = currentSpec ?: return
        val pending = pendingExternalAuth?.takeIf { it.uuid == spec.uuid }
            ?: AccountSessionCoordinator.loadPendingExternalAuth(
                applicationContext, spec.uuid)
                ?.also { pendingExternalAuth = it }
            ?: return
        val ageMs = System.currentTimeMillis() - pending.launchedAtMs
        if (!externalAuthLeftApp && ageMs < 5_000L) {
            // Just launched (or a stale record from this same open): we
            // have not been to the browser and back yet.
            return
        }
        // Pending stays armed until Connected is confirmed, the user
        // cancels, or TTL expiry; every later resume re-checks.
        externalAuthLeftApp = false
        diag(
            "return-check slug=" + pending.connectorSlug.ifEmpty { "?" } +
                " ageMs=$ageMs")
        if (popupWebView != null) destroyPopupWebView()
        AccountSessionCoordinator.emitExternalAuthReturned(
            spec,
            pending.authHost,
            pending.connectorSlug,
        )
        val slug = pending.connectorSlug
        val label = pending.connectorLabel
            .ifEmpty { AccountSessionCoordinator.connectorLabelFor(slug) }
        if (slug.isNotEmpty()) {
            lastConnectorSlug = slug
            lastConnectorLabel = label
            lastConnectorReturnUrl = pending.returnUrl
            lastConnectorVerifyState = ""
            lastConnectorSpecUuid = spec.uuid
            showConnectorStatus(
                AccountSessionLanguage.textIdEn(
                    "Kembali — memeriksa status $label di akun ini…",
                    "Back — checking $label status on this account…",
                ),
                isError = false, showRetry = false, autoHide = false,
            )
        } else {
            showDownloadStatus(
                AccountSessionLanguage.textIdEn(
                    "Kembali — memperbarui status konektor akun ini…",
                    "Back — refreshing this account's connector status…",
                ),
                canOpen = false, showDir = false, isError = false, autoHide = true,
            )
        }
        val main = mainWebView ?: return
        main.evaluateJavascript(
            "try{window.dispatchEvent(new Event('focus'));" +
                "document.dispatchEvent(new Event('visibilitychange'));" +
                "window.dispatchEvent(new Event('online'));}catch(_){}",
            null,
        )
        if (slug.isEmpty()) {
            // Unknown connector: keep the original single refresh.
            uiHandler.postDelayed({
                if (isFinishing || isDestroyed || currentSpec !== spec) {
                    return@postDelayed
                }
                val view = mainWebView ?: return@postDelayed
                val current = view.url
                when {
                    current.isNullOrBlank() || current == "about:blank" ->
                        view.loadUrl(pending.returnUrl.ifBlank { spec.entryUrl })
                    AccountSessionCoordinator.hostMatchesAllowed(
                        Uri.parse(current),
                        spec.allowedHosts,
                    ) -> view.reload()
                    else -> view.loadUrl(pending.returnUrl.ifBlank { spec.entryUrl })
                }
            }, 600L)
            return
        }
        scheduleConnectorVerification(spec, slug, label, pending.returnUrl)
    }

    private fun cancelConnectorVerification() {
        connectorVerifySeq += 1
        for (runnable in connectorVerifyRunnables) {
            uiHandler.removeCallbacks(runnable)
        }
        connectorVerifyRunnables.clear()
    }

    /**
     * Refresh+probe at 0/3/8/15/30/60s after return. Each probe reads the
     * status from inside this account's session (see
     * [buildConnectorProbeScript]); between probes the connectors page
     * is reloaded so a late server-side completion becomes visible.
     * Stops early on a confirmed Connected.
     */
    private fun scheduleConnectorVerification(
        spec: AndroidAccountSessionSpec,
        slug: String,
        label: String,
        returnUrl: String,
    ) {
        cancelConnectorVerification()
        val seq = connectorVerifySeq
        val delaysMs = longArrayOf(
            0L, 3_000L, 8_000L, 15_000L, 30_000L, 60_000L)
        for ((index, delay) in delaysMs.withIndex()) {
            val runnable = Runnable {
                if (seq != connectorVerifySeq || isFinishing || isDestroyed ||
                    currentSpec !== spec
                ) {
                    return@Runnable
                }
                probeConnectorStatus(spec, slug, label) { state, source ->
                    if (seq != connectorVerifySeq || isFinishing ||
                        isDestroyed || currentSpec !== spec
                    ) {
                        return@probeConnectorStatus
                    }
                    lastConnectorVerifyState = state
                    when {
                        state == "connected" -> {
                            cancelConnectorVerification()
                            onConnectorConfirmedConnected(
                                spec,
                                label,
                                returnUrl,
                                source,
                            )
                        }
                        index < delaysMs.lastIndex ->
                            refreshPageForConnectorVerify(spec, returnUrl)
                        else -> onConnectorVerifyFinishedNotConnected(
                            spec,
                            label,
                            state,
                        )
                    }
                }
            }
            connectorVerifyRunnables.add(runnable)
            uiHandler.postDelayed(runnable, delay)
        }
    }

    /**
     * Reload the page the Connect tap came from (connectors/vault/
     * settings) so the next probe reads fresh server state. Never
     * yanks the user out of a chat page they already moved to.
     */
    private fun refreshPageForConnectorVerify(
        spec: AndroidAccountSessionSpec,
        returnUrl: String,
    ) {
        val view = mainWebView ?: return
        val current = view.url
        when {
            current.isNullOrBlank() || current == "about:blank" ->
                view.loadUrl(returnUrl.ifBlank { spec.entryUrl })
            !AccountSessionCoordinator.hostMatchesAllowed(
                Uri.parse(current),
                spec.allowedHosts,
            ) -> view.loadUrl(returnUrl.ifBlank { spec.entryUrl })
            AccountSessionCoordinator.pageHintsConnectFlow(current) ||
                samePath(current, returnUrl) -> view.reload()
            else -> Unit // User already moved on (e.g. chat); probe only.
        }
    }

    private fun samePath(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        val pa = runCatching { Uri.parse(a).path }.getOrNull()
        val pb = runCatching { Uri.parse(b).path }.getOrNull()
        return !pa.isNullOrEmpty() && pa == pb
    }

    /** Server/page-confirmed Connected: say so, and reload once so the
     *  chat surface picks the connector up for immediate use. */
    private fun onConnectorConfirmedConnected(
        spec: AndroidAccountSessionSpec,
        label: String,
        returnUrl: String,
        source: String,
    ) {
        diag("connected slug=$lastConnectorSlug source=$source")
        if (pendingExternalAuth?.uuid == spec.uuid) {
            pendingExternalAuth = null
            externalAuthLeftApp = false
            AccountSessionCoordinator.clearPendingExternalAuth(
                applicationContext, spec.uuid)
        }
        val proof = if (source == "api") {
            AccountSessionLanguage.textIdEn(
                "terkonfirmasi server",
                "confirmed by the server",
            )
        } else {
            AccountSessionLanguage.textIdEn(
                "terkonfirmasi di halaman akun ini",
                "confirmed on this account's page",
            )
        }
        showConnectorStatus(
            AccountSessionLanguage.textIdEn(
                "✓ $label terhubung ke akun ini ($proof) dan siap dipakai.",
                "✓ $label is connected to this account ($proof) and ready to use.",
            ),
            isError = false, showRetry = false, autoHide = true,
        )
        // Reload/refetch so the chat surface picks the connector up.
        val view = mainWebView
        val current = view?.url
        if (view != null && !current.isNullOrBlank() &&
            AccountSessionCoordinator.hostMatchesAllowed(
                Uri.parse(current), spec.allowedHosts)
        ) {
            view.reload()
        } else {
            refreshPageForConnectorVerify(spec, returnUrl)
        }
    }

    /** Final probe did not observe Connected: report honestly, name the
     *  most likely cause, and offer one-tap retry. */
    private fun onConnectorVerifyFinishedNotConnected(
        spec: AndroidAccountSessionSpec,
        label: String,
        state: String,
    ) {
        diag("verify-finished slug=$lastConnectorSlug state=$state")
        val identity = accountIdentityForDialog(spec)
        val sameEmail = if (identity.contains("@")) {
            identity
        } else {
            AccountSessionLanguage.textIdEn(
                "email akun ini",
                "this account's email",
            )
        }
        val text = if (state == "not_connected") {
            AccountSessionLanguage.textIdEn(
                "✕ $label belum terhubung ke akun ini. Penyebab paling mungkin: browser HP login Muse dengan akun lain, jadi connector menempel ke akun itu. " +
                    "Satu langkah manual: di browser HP login Muse dengan $sameEmail, lalu ulangi Connect $label.",
                "✕ $label is not connected to this account yet. Most likely cause: the phone browser is signed in to Muse as a different account, so the connector attached there. " +
                    "One manual step: sign in to Muse in the phone browser as $sameEmail, then repeat Connect $label.",
            )
        } else {
            AccountSessionLanguage.textIdEn(
                "? Status $label belum bisa dipastikan dari halaman ini — belum terkonfirmasi terhubung. " +
                    "Buka halaman Connectors akun ini untuk status sebenarnya, atau cek lagi. " +
                    "Bila browser HP login Muse dengan akun lain selain $sameEmail, connector menempel ke akun itu.",
                "? $label status could not be confirmed from this page — not confirmed connected. " +
                    "Open this account's Connectors page for the real status, or check again. " +
                    "If the phone browser is signed in to Muse as an account other than $sameEmail, the connector attached there.",
            )
        }
        showConnectorStatus(
            text,
            isError = true, showRetry = true, autoHide = false,
        )
    }

    /** Manual "Cek status": probe now, whatever the schedule says. */
    private fun onConnectorCheckClicked() {
        val spec = currentSpec ?: return
        val slug = lastConnectorSlug.ifEmpty {
            pendingExternalAuth?.takeIf { it.uuid == spec.uuid }
                ?.connectorSlug.orEmpty()
        }
        if (slug.isEmpty() || lastConnectorSpecUuid != spec.uuid &&
            pendingExternalAuth?.uuid != spec.uuid
        ) {
            showConnectorDiagnostics()
            return
        }
        val label = lastConnectorLabel.ifEmpty {
            AccountSessionCoordinator.connectorLabelFor(slug)
        }
        diag("manual-check slug=$slug")
        showConnectorStatus(
            AccountSessionLanguage.textIdEn(
                "Memeriksa status $label di akun ini…",
                "Checking $label status on this account…",
            ),
            isError = false, showRetry = false, autoHide = false,
        )
        lastConnectorSlug = slug
        lastConnectorLabel = label
        lastConnectorSpecUuid = spec.uuid
        scheduleConnectorVerification(
            spec, slug, label,
            lastConnectorReturnUrl.ifEmpty { spec.entryUrl })
    }

    private fun onConnectorRetryClicked() {
        val spec = currentSpec ?: return
        if (spec.uuid != lastConnectorSpecUuid || lastConnectorSlug.isEmpty()) {
            hideDownloadBanner()
            return
        }
        val label = lastConnectorLabel.ifEmpty {
            AccountSessionCoordinator.connectorLabelFor(lastConnectorSlug)
        }
        if (lastConnectorVerifyState == "manual" &&
            lastConnectorSlug.isNotEmpty()
        ) {
            // Manual path after a detected click with no navigation:
            // open the known connect URL through the same-account
            // dialog (browser HP / in-app / copy link).
            openExternalAuthTab(
                spec,
                Uri.parse(
                    "https://agent.meta.ai/connectors/connect/" +
                        lastConnectorSlug),
                isPopup = false,
            )
            return
        }
        if (lastConnectorVerifyState == "unknown") {
            // Status was inconclusive: run the verification again.
            showConnectorStatus(
                AccountSessionLanguage.textIdEn(
                    "Memeriksa lagi status $label di akun ini…",
                    "Checking $label status on this account again…",
                ),
                isError = false, showRetry = false, autoHide = false,
            )
            scheduleConnectorVerification(
                spec,
                lastConnectorSlug,
                label,
                lastConnectorReturnUrl,
            )
            return
        }
        // Confirmed not connected: bring the user back to the connectors
        // page to tap Connect again (the old connect URL may carry a
        // one-time state, so it is deliberately not replayed). The
        // same-account dialog will guard the next attempt.
        val view = mainWebView
        val current = view?.url
        if (view != null && lastConnectorReturnUrl.isNotBlank() &&
            !samePath(current, lastConnectorReturnUrl)
        ) {
            view.loadUrl(lastConnectorReturnUrl)
        } else {
            view?.reload()
        }
        showConnectorStatus(
            AccountSessionLanguage.textIdEn(
                "Tap Connect $label lagi di halaman ini — lalu di browser HP pastikan login Muse dengan email yang sama.",
                "Tap Connect $label again on this page — then in the phone browser make sure Muse uses the same email.",
            ),
            isError = false, showRetry = false, autoHide = true,
        )
    }

    /**
     * Probe the connector status from inside this account's WebView
     * session. Callback state is "connected", "not_connected" or
     * "unknown"; source is "api", "dom", "page" or "none".
     */
    private fun probeConnectorStatus(
        spec: AndroidAccountSessionSpec,
        slug: String,
        label: String,
        callback: (String, String) -> Unit,
    ) {
        val view = mainWebView
        if (view == null || currentSpec !== spec) {
            callback("unknown", "none")
            return
        }
        val script = buildConnectorProbeScript(slug, label)
        fun evaluate(stage: Int) {
            val current = mainWebView
            if (current == null || currentSpec !== spec) {
                callback("unknown", "none")
                return
            }
            current.evaluateJavascript(script) { raw ->
                var state = "unknown"
                var source = "none"
                var evidence = ""
                if (!raw.isNullOrBlank() && raw != "null") {
                    runCatching {
                        val decoded = JSONTokener(raw).nextValue() as? String
                        if (decoded != null) {
                            val obj = JSONObject(decoded)
                            state = obj.optString("state", "unknown")
                            source = obj.optString("source", "none")
                            evidence = obj.optString("evidence", "")
                        }
                    }
                }
                if (state != "connected" && state != "not_connected") {
                    state = "unknown"
                }
                // Connected only counts from the API tier or a
                // scoped connector-card DOM read, never page text.
                if (state == "connected" && source == "page") {
                    state = "unknown"
                }
                diag(
                    "probe slug=$slug stage=$stage state=$state " +
                        "source=$source evidence=" +
                        evidence.take(80)
                            .replace(Regex("[^A-Za-z0-9 _./:-]"), ""))
                if (state == "unknown" && stage == 0) {
                    // The probe kicked async fetches; read their
                    // stored result before any reload wipes it.
                    uiHandler.postDelayed({ evaluate(1) }, 3_000L)
                } else {
                    callback(state, source)
                }
            }
        }
        evaluate(0)
    }

    /**
     * Status probe injected into the account page. Evidence tiers,
     * strongest first:
     *
     * 1. Same-origin JSON fetched with this account's own session
     *    cookie (the established /api/... pattern of this app, e.g.
     *    /api/auth/check, /api/profile). No connector endpoint is
     *    documented in this repo, so candidates are (a) URLs the
     *    connectors page itself already fetched (discovered via
     *    PerformanceResourceTiming, GET-only, connect/oauth/callback
     *    paths excluded) and (b) /api/connectors. A response only
     *    counts when strict parsing finds an object that names this
     *    exact connector AND carries an explicit connected/status
     *    field — anything else is inconclusive, never guessed.
     * 2. The rendered DOM of this account's page (connector card with
     *    Connected/Terhubung/Disconnect vs a Connect button).
     * 3. Same-origin HTML of /connectors, text-searched the same way.
     *
     * Async fetches store their result on window.__maamConnVerify;
     * the next scheduled probe reads it. The synchronous return is
     * the best evidence available right now.
     */
    private fun buildConnectorProbeScript(slug: String, label: String): String {
        val terms = AccountSessionCoordinator.connectorSearchTerms(slug, label)
        return CONNECTOR_PROBE_SCRIPT
            .replace("__SLUG_JSON__", JSONObject.quote(slug))
            .replace("__LABEL_JSON__", JSONObject.quote(label))
            .replace("__TERMS_JSON__", JSONArray(terms).toString())
    }
    // Non-http(s) main-frame navigations: OAuth deep-link callbacks return to
    // the app, mailto/tel/etc. go to their handler app, intent:// is parsed
    // with its component stripped. Everything else is swallowed.
    private fun handleExternalScheme(uri: Uri, isPopup: Boolean): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        when (scheme) {
            "cue", "cuedev", "hark-desktop", "musemultiapp" -> {
                AccountSessionCoordinator.emitOAuthCallback(applicationContext, uri.toString())
                if (isPopup) destroyPopupWebView()
                // Only refresh when this callback completes an external
                // browser flow we launched; an in-WebView login callback
                // is handled by the page/JS event as before.
                if (pendingExternalAuth != null) {
                    markExternalAuthReturned(
                        AccountSessionCoordinator.connectorSlugFromCallbackUrl(
                            uri.toString(),
                        ),
                    )
                }
            }
            "mailto", "tel", "sms", "smsto", "geo", "market" -> {
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, uri).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                        },
                    )
                }
                if (isPopup) destroyPopupWebView()
            }
            "intent" -> {
                val parsed = runCatching {
                    Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                }.getOrNull()
                val fallback = parsed?.getStringExtra("browser_fallback_url")
                val launched = parsed != null && runCatching {
                    parsed.component = null
                    parsed.selector = null
                    parsed.addCategory(Intent.CATEGORY_BROWSABLE)
                    startActivity(parsed)
                }.isSuccess
                if (!launched && !fallback.isNullOrBlank()) {
                    runCatching { Uri.parse(fallback) }.getOrNull()
                        ?.takeIf {
                            it.scheme.equals("https", ignoreCase = true) ||
                                it.scheme.equals("http", ignoreCase = true)
                        }
                        ?.let { openExternalBrowser(it) }
                }
                if (isPopup) destroyPopupWebView()
            }
        }
        return true
    }

    // A second window.open / target=_blank while the auth popup is already
    // open (or a child window opened from inside the popup). We keep a
    // single popup slot, so intercept the extra window's first navigation
    // on a transient WebView and route it: auth/allowed URLs load in the
    // existing popup (same account profile), plain external links go to the
    // system browser. window.opener/postMessage to the extra window is not
    // preserved in this fallback path.
    private fun routeExtraWindow(
        spec: AndroidAccountSessionSpec,
        resultMsg: Message,
    ): Boolean {
        val transient = WebView(this)
        if (supportsMultiProfile()) {
            runCatching { WebViewCompat.setProfile(transient, spec.uuid) }
        }
        var routed = false
        transient.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (!request.isForMainFrame) return false
                val uri = request.url ?: return true
                val raw = uri.toString()
                if (raw == "about:blank" || raw == "about:srcdoc") return false
                if (routed) return true
                routed = true
                val scheme = uri.scheme?.lowercase().orEmpty()
                when {
                    scheme != "http" && scheme != "https" ->
                        handleExternalScheme(uri, isPopup = false)
                    // Extra window for a connect/OAuth flow (e.g. Connect
                    // tapped again, or a child window from the popup):
                    // same phone-browser routing as the first popup.
                    (AccountSessionCoordinator.isConnectorConnectUrl(uri) ||
                        (AccountSessionCoordinator.isStrongOAuthUrl(uri) &&
                            (popupUserGesture || connectIntentArmed(spec) ||
                                AccountSessionCoordinator.pageHintsConnectFlow(
                                    mainWebView?.url,
                                )))) &&
                        openExternalAuthTab(spec, uri, isPopup = true) -> Unit
                    AccountSessionCoordinator.isAccountNavigable(uri, spec.allowedHosts) ||
                        AccountSessionCoordinator.isOAuthFlowUrl(uri) -> {
                        val popup = popupWebView
                        if (popup != null) {
                            popupAuthFlow = true
                            popup.loadUrl(raw)
                        } else {
                            openExternalBrowser(uri)
                        }
                    }
                    else -> {
                        val target = AccountSessionCoordinator.unwrapLinkShim(uri) ?: uri
                        openExternalBrowser(target)
                    }
                }
                uiHandler.post { runCatching { transient.destroy() } }
                return true
            }
        }
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: run {
            transient.destroy()
            return false
        }
        transport.webView = transient
        resultMsg.sendToTarget()
        uiHandler.postDelayed({
            if (!routed) runCatching { transient.destroy() }
        }, 30_000L)
        return true
    }

    /**
     * Navigation policy for the account WebView (main frame and auth popup).
     *
     * - User-triggered connect/OAuth (connector-connect URL, strong OAuth
     *   URL on a gesture / from a connectors-vault page / redirect hop
     *   right after a Connect tap) opens in the phone browser / Custom
     *   Tab, where the user's saved accounts are, after a same-account
     *   confirmation for connector flows (the server binds the
     *   connection to the Muse account signed in in that browser). On
     *   return the connector status is verified from this account's own
     *   session (see checkExternalAuthReturn).
     * - Provider hosts load in-app. Known OAuth hosts and OAuth-looking
     *   URLs also still load in-app when they are NOT user-triggered
     *   (gesture-less popup), preserving opener/postMessage and this
     *   profile's cookie jar for flows that depend on them.
     * - Once a popup is in an in-app auth flow, its whole https redirect
     *   chain stays in-app (unknown intermediate IdP hosts included).
     * - A plain external link (chat link click, target=_blank, window.open)
     *   opens in the system browser; the chat page stays put.
     * - Server redirects and JS-driven navigations in the main frame are
     *   allowed in-app: that is how main-frame Connect flows leave for an
     *   unknown provider host, and Back walks history back to the account.
     *
     * Previously every non-allowed https navigation was treated as a
     * possible download, probed with a bare GET, and then swallowed when it
     * turned out to be a web page — which made chat links dead and burned
     * one-time/OAuth URLs. Downloads are now only intercepted on explicit
     * download hints.
     */
    private fun decideMainFrameOverride(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        request: WebResourceRequest,
        isPopup: Boolean,
    ): Boolean {
        val uri = request.url ?: return true
        val raw = uri.toString()
        if (raw == "about:blank" || raw == "about:srcdoc") {
            return false
        }
        if (raw.startsWith("blob:", ignoreCase = true)) {
            val innerUri = runCatching { Uri.parse(raw.substring(5)) }.getOrNull()
            val allowed = AccountSessionCoordinator.isAccountNavigable(innerUri, spec.allowedHosts)
            if (allowed) {
                handleDownloadRequest(view, spec, raw, null, null, null, isPopup)
            } else if (isPopup) {
                destroyPopupWebView()
            }
            return true
        }
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "data") {
            handleDownloadRequest(view, spec, raw, null, null, null, isPopup)
            return true
        }
        if (scheme != "http" && scheme != "https") {
            return handleExternalScheme(uri, isPopup)
        }

        if (!isPopup && request.hasGesture() && !request.isRedirect) {
            lastMainGestureAtMs = System.currentTimeMillis()
            lastMainGestureOnAllowedHost =
                AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
        }

        // Judge link-shim URLs by their wrapped destination.
        val unwrapped = AccountSessionCoordinator.unwrapLinkShim(uri)
        if (unwrapped != null) {
            if (isUserTriggeredExternalAuth(view, spec, unwrapped, request, isPopup) &&
                openExternalAuthTab(spec, unwrapped, isPopup)
            ) {
                return true
            }
            return if (AccountSessionCoordinator.isAccountNavigable(unwrapped, spec.allowedHosts) ||
                AccountSessionCoordinator.isOAuthFlowUrl(unwrapped)
            ) {
                if (isPopup) popupAuthFlow = true
                view.loadUrl(unwrapped.toString())
                true
            } else {
                if (!isPopup || popupAuthFlow || popupUserGesture || request.hasGesture()) {
                    openExternalBrowser(unwrapped)
                }
                if (isPopup && !popupAuthFlow) destroyPopupWebView()
                true
            }
        }

        val allowed = AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
        val oauthFlow = AccountSessionCoordinator.isOAuthFlowUrl(uri)
        val downloadHint = shouldInterceptUrlAsDownload(
            uri,
            checkExtension = !oauthFlow && (request.isRedirect || !allowed),
        )
        if (downloadHint && !oauthFlow) {
            handleDownloadRequest(
                view = view,
                spec = spec,
                url = raw,
                userAgent = view.settings.userAgentString,
                contentDisposition = null,
                mimeType = null,
                isPopup = isPopup,
            )
            return true
        }

        // User-triggered connect/OAuth goes to the phone browser / Custom
        // Tab, where the saved Google/GitHub accounts are — not the
        // WebView (no saved accounts there, and Google may refuse WebView
        // OAuth outright). This check must precede the in-app navigable
        // check: the connector-connect URL is on an allowed meta.ai host
        // and OAuth hosts are navigable for the gesture-less fallback.
        // If no browser can take it, fall through and load in-app.
        if (isUserTriggeredExternalAuth(view, spec, uri, request, isPopup) &&
            openExternalAuthTab(spec, uri, isPopup)
        ) {
            return true
        }

        if (AccountSessionCoordinator.isAccountNavigable(uri, spec.allowedHosts) || oauthFlow) {
            if (isPopup) popupAuthFlow = true
            return false
        }

        if (isPopup) {
            if (popupAuthFlow && scheme == "https") {
                // Redirect chain inside an auth popup (unknown IdP hop,
                // provider dashboard, ...): stay in the account profile.
                return false
            }
            // Plain external link opened as a popup (target=_blank /
            // window.open): hand it to the system browser, unless the
            // popup had no user gesture (popunder), which is dropped.
            if (popupUserGesture || request.hasGesture()) {
                openExternalBrowser(uri)
            }
            destroyPopupWebView()
            return true
        }

        if (request.method.equals("GET", ignoreCase = true) &&
            request.hasGesture() && !request.isRedirect
        ) {
            // User tapped an external link in the chat page.
            openExternalBrowser(uri)
            return true
        }
        // Redirect chain or JS-driven navigation (main-frame Connect flow,
        // form POST to an IdP, ...): let it load in-app.
        return false
    }

    private fun handleDownloadRequest(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        isPopup: Boolean,
        probeAttachment: Boolean = false,
    ) {
        if (url.isNullOrBlank()) return
        if (currentSpec !== spec || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
            return
        }
        val gen = activeSessionGeneration.get()
        val hiddenPopup = isPopup && popupOverlayRoot.visibility != View.VISIBLE
        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                val defaultName = sanitizeDownloadFilename(
                    parseContentDispositionFilename(contentDisposition),
                    mimeType,
                )
                val source = if (hiddenPopup) mainWebView ?: view else view
                startBlobDownload(source, gen, url, defaultName, mimeType, hiddenPopup && source === view)
            }
            url.startsWith("data:", ignoreCase = true) -> {
                startDataDownload(gen, url, contentDisposition, mimeType)
            }
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> {
                val guessed = parseContentDispositionFilename(contentDisposition)
                    ?: runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
                val initialName = sanitizeDownloadFilename(guessed, mimeType)
                val profileCookies = runCatching {
                    if (supportsMultiProfile()) {
                        WebViewCompat.getProfile(view).cookieManager
                    } else {
                        android.webkit.CookieManager.getInstance()
                    }
                }.getOrNull()
                val refererUrl = view.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: mainWebView?.url
                val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: view.settings.userAgentString
                startHttpDownload(
                    sessionGen = gen,
                    spec = spec,
                    rawUrl = url,
                    initialName = initialName,
                    declaredMime = mimeType,
                    userAgent = effectiveUa,
                    refererUrl = refererUrl,
                    profileCookieManager = profileCookies,
                    probeAttachment = probeAttachment,
                )
            }
            else -> {
                showDownloadStatus(
                    AccountSessionLanguage.text("暂不支持此下载链接协议", "Unsupported download link protocol"),
                    canOpen = false, showDir = false, isError = true, autoHide = true,
                )
            }
        }
        if (hiddenPopup && (!url.startsWith("blob:", ignoreCase = true) || mainWebView != null)) {
            uiHandler.post {
                if (view === popupWebView && popupOverlayRoot.visibility != View.VISIBLE) destroyPopupWebView()
            }
        }
    }

    private fun resolveJavaNetProxy(proxyUrl: String?): Proxy? {
        val cleaned = proxyUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        return runCatching {
            val u = Uri.parse(cleaned)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val port = if (u.port > 0) u.port else return@runCatching null
            when (scheme) {
                "http", "https" -> Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                "socks", "socks4", "socks5", "socks5h" -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                else -> null
            }
        }.getOrNull()
    }

    private fun startHttpDownload(
        sessionGen: Long,
        spec: AndroidAccountSessionSpec,
        rawUrl: String,
        initialName: String,
        declaredMime: String?,
        userAgent: String,
        refererUrl: String?,
        profileCookieManager: android.webkit.CookieManager?,
        probeAttachment: Boolean,
    ) {
        if (!probeAttachment) {
            showDownloadStatus(
                AccountSessionLanguage.text("正在下载：$initialName…", "Downloading $initialName…"),
                canOpen = false, showDir = false, isError = false, autoHide = false,
            )
        }
        val executor = if (probeAttachment) probeExecutor else downloadExecutor
        executor.execute {
            if (sessionGen != activeSessionGeneration.get()) return@execute
            var conn: HttpURLConnection? = null
            var confirmedDownload = !probeAttachment
            try {
                val downloadProxy = resolveJavaNetProxy(spec.proxyUrl)
                check(spec.proxyUrl.isNullOrBlank() || downloadProxy != null) {
                    AccountSessionLanguage.text("下载无法应用账号代理", "Could not apply the account proxy to the download")
                }
                val initialParsed = URL(rawUrl)
                var currentUrl = initialParsed
                for (hop in 0 until 10) {
                    if (sessionGen != activeSessionGeneration.get()) return@execute
                    val scheme = currentUrl.protocol.lowercase()
                    if (scheme != "https" && (probeAttachment || scheme != "http")) {
                        throw IllegalArgumentException(AccountSessionLanguage.text("不支持的下载地址协议", "Unsupported download URL protocol"))
                    }
                    val rawConn = if (downloadProxy != null) {
                        currentUrl.openConnection(downloadProxy)
                    } else {
                        currentUrl.openConnection()
                    }
                    val connection = (rawConn as HttpURLConnection).apply {
                        connectTimeout = if (probeAttachment) 8_000 else 20_000
                        readTimeout = 60_000
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        if (userAgent.isNotEmpty()) setRequestProperty("User-Agent", userAgent)
                        if (!probeAttachment && isSameSiteOrAllowedHost(initialParsed.host, currentUrl.host, spec.allowedHosts)) {
                            profileCookieManager?.getCookie(currentUrl.toString())
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { setRequestProperty("Cookie", it) }
                            if (!refererUrl.isNullOrBlank() &&
                                isSameSiteOrAllowedHost(initialParsed.host, Uri.parse(refererUrl).host, spec.allowedHosts)
                            ) {
                                setRequestProperty("Referer", refererUrl)
                            }
                        }
                    }
                    conn = connection
                    val code = connection.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == HttpURLConnection.HTTP_SEE_OTHER ||
                        code == 307 ||
                        code == 308
                    ) {
                        val loc = connection.getHeaderField("Location")
                        connection.disconnect()
                        conn = null
                        if (loc.isNullOrBlank()) throw IllegalStateException(AccountSessionLanguage.text("下载重定向缺少目标地址", "Download redirect missing target URL"))
                        currentUrl = URL(currentUrl, loc)
                        continue
                    }
                    break
                }
                if (sessionGen != activeSessionGeneration.get()) return@execute
                val response = conn ?: throw IllegalStateException(AccountSessionLanguage.text("下载重定向次数过多", "Too many download redirects"))
                val status = response.responseCode
                if (status !in 200..299) {
                    throw IllegalStateException(AccountSessionLanguage.text("服务器返回错误状态（HTTP $status）", "Server error (HTTP $status)"))
                }
                val contentDisp = response.getHeaderField("Content-Disposition")
                val serverMime = response.contentType ?: declaredMime
                if (probeAttachment &&
                    !contentDisp?.substringBefore(';')?.trim().equals("attachment", ignoreCase = true) &&
                    !serverMime?.substringBefore(';')?.trim().equals("application/octet-stream", ignoreCase = true)
                ) {
                    return@execute
                }
                val rawName = parseContentDispositionFilename(contentDisp)
                    ?: runCatching { URLUtil.guessFileName(currentUrl.toString(), contentDisp, serverMime) }.getOrNull()
                    ?: initialName
                val finalName = sanitizeDownloadFilename(rawName, serverMime)
                val finalMime = resolveMimeType(finalName, serverMime)
                confirmedDownload = true
                if (probeAttachment) {
                    uiHandler.post {
                        if (activeSessionGeneration.get() == sessionGen) {
                            showDownloadStatus(
                                AccountSessionLanguage.text("正在下载：$finalName…", "Downloading $finalName…"),
                                canOpen = false, showDir = false, isError = false, autoHide = false,
                            )
                        }
                    }
                }
                val saved = response.inputStream.use { input ->
                    AndroidDownloads.save(applicationContext, finalName, finalMime) { out ->
                        copyStreamWithCheck(input, out, sessionGen)
                    }
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                if (confirmedDownload) {
                    onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("网络下载失败", "Network download failed"))
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun startDataDownload(
        sessionGen: Long,
        dataUrl: String,
        contentDisposition: String?,
        declaredMime: String?,
    ) {
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 5) {
            showDownloadStatus(
                AccountSessionLanguage.text("无效的数据下载链接", "Invalid data download link"),
                canOpen = false, showDir = false, isError = true, autoHide = true,
            )
            return
        }
        val meta = dataUrl.substring(5, commaIdx)
        val payload = dataUrl.substring(commaIdx + 1)
        val isBase64 = meta.split(';').any { it.trim().equals("base64", ignoreCase = true) }
        val dataMime = meta.substringBefore(';').trim().ifEmpty { declaredMime ?: "application/octet-stream" }
        val fileName = sanitizeDownloadFilename(parseContentDispositionFilename(contentDisposition), dataMime)
        showDownloadStatus(
            AccountSessionLanguage.text("正在保存：$fileName…", "Saving $fileName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        downloadExecutor.execute {
            try {
                val bytes = if (isBase64) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
                }
                val finalMime = resolveMimeType(fileName, dataMime)
                val saved = AndroidDownloads.save(applicationContext, fileName, finalMime) { out ->
                    out.write(bytes)
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("保存数据失败", "Failed to save data"))
            }
        }
    }

    private fun startBlobDownload(
        view: WebView,
        sessionGen: Long,
        blobUrl: String,
        defaultName: String,
        mimeType: String?,
        isPopup: Boolean,
    ) {
        val token = UUID.randomUUID().toString()
        synchronized(blobLock) {
            pendingBlobTokens[token] = BlobInitMeta(
                generation = sessionGen,
                defaultName = defaultName,
                fallbackMime = mimeType?.trim().orEmpty(),
            )
        }
        showDownloadStatus(
            AccountSessionLanguage.text("正在下载：$defaultName…", "Downloading $defaultName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        val quotedToken = JSONObject.quote(token)
        val quotedUrl = JSONObject.quote(blobUrl)
        val js = """
            (() => {
              const token = $quotedToken;
              const blobUrl = $quotedUrl;
              const bridge = window.$ANDROID_DOWNLOAD_BRIDGE_NAME;
              if (!bridge) return;
              (async () => {
                try {
                  const pending = window.__maamBlobDownloads;
                  const request = pending?.get(blobUrl);
                  pending?.delete(blobUrl);
                  const hintName = request?.name || '';
                  let blob = request?.blob;
                  if (!blob) {
                    const response = await fetch(blobUrl);
                    if (!response.ok) throw new Error('HTTP ' + response.status);
                    blob = await response.blob();
                  }
                  if (blob.size > $MAX_BLOB_DOWNLOAD_BYTES) {
                    throw new Error(${JSONObject.quote(AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))});
                  }
                  const mime = blob.type || '';
                  bridge.beginBlobDownload(token, hintName, mime);
                  const chunkSize = 384 * 1024;
                  let offset = 0;
                  while (offset < blob.size) {
                    const slice = blob.slice(offset, offset + chunkSize);
                    const buf = await slice.arrayBuffer();
                    const bytes = new Uint8Array(buf);
                    let binary = '';
                    const step = 0x8000;
                    for (let i = 0; i < bytes.length; i += step) {
                      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                    }
                    bridge.appendBlobChunk(token, btoa(binary));
                    offset += chunkSize;
                  }
                  bridge.finishBlobDownload(token, ${if (isPopup) "true" else "false"});
                } catch (e) {
                  try {
                    bridge.failBlobDownload(token, (e && e.message) ? String(e.message) : ${JSONObject.quote(AccountSessionLanguage.text("读取 Blob 文件失败", "Failed to read blob file"))}, ${if (isPopup) "true" else "false"});
                  } catch (_) {}
                }
              })();
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private inner class AndroidBlobDownloadBridge {
        @JavascriptInterface
        fun beginBlobDownload(token: String, hintName: String, mimeType: String) {
            val meta = synchronized(blobLock) {
                val m = pendingBlobTokens.remove(token) ?: return
                if (m.generation != activeSessionGeneration.get()) return
                m
            }
            val effectiveMime = mimeType.trim().ifEmpty { meta.fallbackMime }
            val resolvedName = sanitizeDownloadFilename(
                hintName.trim().ifEmpty { meta.defaultName },
                effectiveMime,
            )
            val tmpDir = File(applicationContext.cacheDir, "dl_tmp").apply { mkdirs() }
            val tempFile = File(tmpDir, "blob_${UUID.randomUUID()}.part")
            try {
                val fos = FileOutputStream(tempFile)
                val session = BlobTransferSession(
                    token = token,
                    generation = meta.generation,
                    defaultName = resolvedName,
                    tempFile = tempFile,
                    stream = fos,
                    mimeType = effectiveMime,
                    hintName = hintName.trim(),
                )
                synchronized(blobLock) {
                    if (meta.generation != activeSessionGeneration.get()) {
                        runCatching { fos.close() }
                        tempFile.delete()
                        return
                    }
                    activeBlobSessions[token] = session
                }
                uiHandler.post {
                    if (activeSessionGeneration.get() == meta.generation) {
                        showDownloadStatus(
                            AccountSessionLanguage.text("正在下载：$resolvedName…", "Downloading $resolvedName…"),
                            canOpen = false, showDir = false, isError = false, autoHide = false,
                        )
                    }
                }
            } catch (t: Throwable) {
                tempFile.delete()
                onDownloadFailed(meta.generation, t.message ?: AccountSessionLanguage.text("无法创建临时下载文件", "Failed to create temporary download file"))
            }
        }

        @JavascriptInterface
        fun appendBlobChunk(token: String, base64Chunk: String) {
            val session = synchronized(blobLock) { activeBlobSessions[token] } ?: return
            if (session.generation != activeSessionGeneration.get()) {
                abortBlobSession(token)
                return
            }
            try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                synchronized(blobLock) {
                    val active = activeBlobSessions[token] ?: return
                    if (active.generation != activeSessionGeneration.get()) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        return
                    }
                    if (active.totalBytes + bytes.size > MAX_BLOB_DOWNLOAD_BYTES) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        onDownloadFailed(active.generation, AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))
                        return
                    }
                    active.stream.write(bytes)
                    active.totalBytes += bytes.size
                }
            } catch (t: Throwable) {
                abortBlobSession(token)
                onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("写入下载分片失败", "Failed to write download chunk"))
            }
        }

        @JavascriptInterface
        fun finishBlobDownload(token: String, closeHiddenPopup: Boolean) {
            val session = synchronized(blobLock) { activeBlobSessions.remove(token) }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if ((session == null || session.generation == activeSessionGeneration.get()) &&
                        popupOverlayRoot.visibility != View.VISIBLE
                    ) {
                        destroyPopupWebView()
                    }
                }
            }
            if (session == null) return
            runCatching {
                session.stream.flush()
                session.stream.close()
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if (session.generation == activeSessionGeneration.get() && popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (session.generation != activeSessionGeneration.get()) {
                session.tempFile.delete()
                return
            }
            val finalName = sanitizeDownloadFilename(
                session.hintName.ifEmpty { session.defaultName },
                session.mimeType,
            )
            val finalMime = resolveMimeType(finalName, session.mimeType)
            downloadExecutor.execute {
                try {
                    val saved = FileInputStream(session.tempFile).use { input ->
                        AndroidDownloads.save(applicationContext, finalName, finalMime) { out ->
                            copyStreamWithCheck(input, out, session.generation)
                        }
                    }
                    onDownloadCompleted(session.generation, saved)
                } catch (t: Throwable) {
                    onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("导出文件失败", "Failed to export file"))
                } finally {
                    session.tempFile.delete()
                }
            }
        }

        @JavascriptInterface
        fun failBlobDownload(token: String, reason: String, closeHiddenPopup: Boolean) {
            val gen = abortBlobSession(token) ?: synchronized(blobLock) {
                pendingBlobTokens.remove(token)?.generation
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if ((gen == null || gen == activeSessionGeneration.get()) && popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (gen != null) {
                onDownloadFailed(gen, reason.ifBlank { AccountSessionLanguage.text("下载失败", "Download failed") })
            }
        }
    }

    fun evaluateMainWebViewJs(script: String) {
        val wv = mainWebView ?: return
        wv.evaluateJavascript(script, null)
    }

    private fun isDesktopActionReadOnly(tool: String, args: JSONObject?): Boolean {
        return when (tool.lowercase()) {
            "desktop_ui_tree", "desktop_screenshot", "desktop_browser" -> true
            "desktop_file" -> args?.optString("action", "read")?.lowercase() != "write"
            "desktop_clipboard" -> args?.optString("action", "read")?.lowercase() == "read"
            else -> false
        }
    }

    private fun parseDesktopActionBatch(rawJson: String): Pair<Boolean, String>? {
        val parsed = runCatching { JSONTokener(rawJson.trim()).nextValue() }.getOrNull() ?: return null
        val arr = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> JSONArray().put(parsed)
            else -> return null
        }
        if (arr.length() == 0 || arr.length() > 6) return null
        var allReadOnly = true
        val lines = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: return null
            val tool = (item.optString("tool").ifBlank { item.optString("name") }).trim()
            if (tool.isBlank()) return null
            val args = item.optJSONObject("args") ?: item.optJSONObject("arguments")
            if (!isDesktopActionReadOnly(tool, args)) {
                allReadOnly = false
            }
            val target = (item.optString("target").ifBlank {
                item.optString("device").ifBlank { item.optString("host") }
            }).trim()
            val detail = when (tool.lowercase()) {
                "desktop_shell" -> args?.optString("command")?.take(120) ?: ""
                "desktop_file", "desktop_send_file" -> args?.optString("path")?.take(120) ?: ""
                "desktop_open" -> args?.optString("target")?.take(120) ?: ""
                else -> ""
            }
            val head = if (target.isNotEmpty()) "$tool @ $target" else tool
            lines.add(if (detail.isNotEmpty()) "• $head: $detail" else "• $head")
        }
        return Pair(allReadOnly, lines.joinToString("\n"))
    }

    private fun notifyDesktopActionRejected(requestId: String) {
        val reqJson = JSONObject.quote(requestId)
        val payload = JSONObject().apply {
            put("ok", false)
            put("hostName", AccountSessionLanguage.text("本机", "Local"))
            put("summaryText", AccountSessionLanguage.text("用户已拒绝在远程电脑执行该操作", "User declined remote desktop action"))
        }.toString()
        evaluateMainWebViewJs("window.__diehaoOnDesktopResult && window.__diehaoOnDesktopResult($reqJson, $payload);")
    }

    private inner class AndroidDesktopBridge {
        @JavascriptInterface
        fun postAction(requestId: String, rawJson: String, @Suppress("UNUSED_PARAMETER") ignoredApproved: Boolean) {
            val spec = currentSpec ?: return
            val parsed = parseDesktopActionBatch(rawJson)
            if (parsed == null) {
                runOnUiThread { notifyDesktopActionRejected(requestId) }
                return
            }
            val (allReadOnly, summary) = parsed
            if (allReadOnly) {
                AccountSessionCoordinator.emitDesktopActionRequested(
                    spec = spec,
                    requestId = requestId,
                    rawJson = rawJson,
                    approvedByUser = false,
                )
                return
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    notifyDesktopActionRejected(requestId)
                    return@runOnUiThread
                }
                AlertDialog.Builder(this@AccountWebActivity)
                    .setTitle(AccountSessionLanguage.text("确认远程执行电脑操作", "Confirm Remote Desktop Action"))
                    .setMessage(summary)
                    .setPositiveButton(AccountSessionLanguage.text("允许执行", "Allow")) { _, _ ->
                        AccountSessionCoordinator.emitDesktopActionRequested(
                            spec = spec,
                            requestId = requestId,
                            rawJson = rawJson,
                            approvedByUser = true,
                        )
                    }
                    .setNegativeButton(AccountSessionLanguage.text("拒绝", "Deny")) { _, _ ->
                        notifyDesktopActionRejected(requestId)
                    }
                    .setOnCancelListener {
                        notifyDesktopActionRejected(requestId)
                    }
                    .show()
            }
        }
    }

    private fun abortBlobSession(token: String): Long? {
        val session = synchronized(blobLock) { activeBlobSessions.remove(token) } ?: return null
        runCatching { session.stream.close() }
        session.tempFile.delete()
        return session.generation
    }

    private fun cancelAllBlobTransfers() {
        val sessions = synchronized(blobLock) {
            pendingBlobTokens.clear()
            activeBlobSessions.values.toList().also { activeBlobSessions.clear() }
        }
        for (s in sessions) {
            runCatching { s.stream.close() }
            s.tempFile.delete()
        }
    }

    private fun copyStreamWithCheck(input: InputStream, output: OutputStream, sessionGen: Long) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted || sessionGen != activeSessionGeneration.get()) {
                throw InterruptedException(AccountSessionLanguage.text("会话已切换", "Session switched"))
            }
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
        output.flush()
    }

    private fun onDownloadCompleted(sessionGen: Long, saved: AndroidDownloads.Saved) {
        uiHandler.post {
            if (isFinishing || isDestroyed || sessionGen != activeSessionGeneration.get()) return@post
            lastDownloadedUri = saved.openUri
            lastDownloadedMime = saved.mimeType
            lastDownloadedFallbackDir = saved.directory
            val prefix = if (saved.publicDownloads) {
                AccountSessionLanguage.text("已保存到「下载」：", "Saved to Downloads: ")
            } else {
                AccountSessionLanguage.text("已保存（应用下载目录）：", "Saved to app downloads: ")
            }
            showDownloadStatus(
                text = "$prefix${saved.filename}",
                canOpen = saved.openUri != null,
                showDir = saved.publicDownloads,
                isError = false,
                autoHide = true,
            )
        }
    }

    private fun onDownloadFailed(sessionGen: Long, reason: String) {
        uiHandler.post {
            if (isFinishing || isDestroyed || sessionGen != activeSessionGeneration.get()) return@post
            lastDownloadedUri = null
            showDownloadStatus(
                text = AccountSessionLanguage.text("下载失败：$reason", "Download failed: $reason"),
                canOpen = false,
                showDir = false,
                isError = true,
                autoHide = true,
            )
        }
    }

    private fun showDownloadStatus(
        text: String,
        canOpen: Boolean,
        showDir: Boolean,
        isError: Boolean,
        autoHide: Boolean,
    ) {
        // A sticky connector verdict (retry/check visible) is not
        // overwritten by a download status.
        if (bannerKind == "connector" &&
            downloadBannerRoot.visibility == View.VISIBLE &&
            connectorRetryBtn.visibility == View.VISIBLE
        ) {
            diag("download-banner-suppressed connector-sticky")
            return
        }
        bannerKind = "download"
        cancelDownloadBannerTimer()
        downloadBannerText.maxLines = 2
        downloadBannerText.text = text
        downloadBannerText.setTextColor(
            Color.parseColor(if (isError) "#B91C1C" else "#111827")
        )
        downloadOpenBtn.visibility = if (canOpen) View.VISIBLE else View.GONE
        downloadDirBtn.visibility = if (showDir) View.VISIBLE else View.GONE
        connectorRetryBtn.visibility = View.GONE
        connectorCheckBtn.visibility = View.GONE
        connectorDiagBtn.visibility = View.GONE
        downloadBannerRoot.visibility = View.VISIBLE
        if (autoHide) {
            val task = Runnable { hideDownloadBanner() }
            downloadBannerHideRunnable = task
            uiHandler.postDelayed(task, 10_000L)
        }
    }

    /**
     * Connector-status banner (same surface as the download banner):
     * longer honest text, optional Retry button, optional stickiness
     * for a final not-connected verdict the user must act on.
     */
    private fun showConnectorStatus(
        text: String,
        isError: Boolean,
        showRetry: Boolean,
        autoHide: Boolean,
    ) {
        bannerKind = "connector"
        cancelDownloadBannerTimer()
        downloadBannerText.maxLines = 6
        downloadBannerText.text = text
        downloadBannerText.setTextColor(
            Color.parseColor(if (isError) "#B91C1C" else "#111827")
        )
        downloadOpenBtn.visibility = View.GONE
        downloadDirBtn.visibility = View.GONE
        connectorRetryBtn.visibility = if (showRetry) View.VISIBLE else View.GONE
        connectorCheckBtn.visibility =
            if (showRetry || isError) View.VISIBLE else View.GONE
        connectorDiagBtn.visibility =
            if (showRetry || isError) View.VISIBLE else View.GONE
        downloadBannerRoot.visibility = View.VISIBLE
        if (autoHide) {
            val task = Runnable { hideDownloadBanner() }
            downloadBannerHideRunnable = task
            uiHandler.postDelayed(task, 12_000L)
        }
    }

    private fun cancelDownloadBannerTimer() {
        downloadBannerHideRunnable?.let { uiHandler.removeCallbacks(it) }
        downloadBannerHideRunnable = null
    }

    private fun hideDownloadBanner() {
        cancelDownloadBannerTimer()
        bannerKind = ""
        connectorCheckBtn.visibility = View.GONE
        connectorDiagBtn.visibility = View.GONE
        downloadBannerRoot.visibility = View.GONE
    }

    private fun openLastDownloadedFile() {
        val uri = lastDownloadedUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, lastDownloadedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val generic = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { startActivity(generic) }.isFailure) {
                showDownloadStatus(
                    text = AccountSessionLanguage.text(
                        "暂无可直接打开此格式的应用，请点「下载目录」查看",
                        "No app can open this file type. Find it in Downloads.",
                    ),
                    canOpen = false,
                    showDir = true,
                    isError = false,
                    autoHide = true,
                )
            }
        } catch (_: Throwable) {
            openDownloadsFolder()
        }
    }

    private fun openDownloadsFolder() {
        val openedDownloads = runCatching {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        }.isSuccess
        if (openedDownloads) return

        val openedDoc = runCatching {
            val docIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivity(docIntent)
        }.isSuccess
        if (!openedDoc) {
            val hint = lastDownloadedFallbackDir?.absolutePath
                ?: AccountSessionLanguage.text("系统「文件管理 -> 下载」", "Files → Downloads")
            showDownloadStatus(
                text = AccountSessionLanguage.text("请前往 $hint 查看已下载文件", "Find downloaded files in $hint"),
                canOpen = lastDownloadedUri != null,
                showDir = false,
                isError = false,
                autoHide = true,
            )
        }
    }
}
