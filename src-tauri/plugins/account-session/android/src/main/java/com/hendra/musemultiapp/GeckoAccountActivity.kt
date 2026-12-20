package com.hendra.musemultiapp

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsClient
import androidx.core.graphics.PathParser
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.browser.customtabs.CustomTabsIntent
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.io.File

/**
 * GeckoView account browser. Same slim top toolbar as the WebView
 * browser (back arrow, puzzle, Refresh). Each account gets its own
 * GeckoSession contextId so cookies/storage are isolated per account.
 * Extension popups open in a small panel anchored top-right, driven by
 * WebExtension.ActionDelegate.onTogglePopup/onOpenPopup.
 */
class GeckoAccountActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_UUID = "gecko_uuid"
        const val EXTRA_ENTRY_URL = "gecko_entry_url"
        const val EXTRA_ALIAS = "gecko_alias"
        private const val REQ_PICK_EXTENSION = 7101
        private const val REQ_FILE_UPLOAD = 7102
        private const val REQ_ANDROID_PERMISSIONS = 7103
        // Popup that has not finished loading by then stops spinning
        // forever and offers Muat ulang / Options instead.
        private const val POPUP_WATCHDOG_MS = 10_000L
        // Action click that produces no popup by then falls back to
        // the options page (or an honest error) instead of silence.
        private const val ACTION_CLICK_TIMEOUT_MS = 6_000L
    }

    private lateinit var geckoView: GeckoView
    private lateinit var contentRoot: FrameLayout
    private lateinit var panelRoot: FrameLayout
    private var session: GeckoSession? = null
    private var popupSession: GeckoSession? = null
    private var popupView: GeckoView? = null
    // Connect/OAuth child session: full-screen overlay, completely
    // separate from the extension panel. Sharing panelRoot/popupSession
    // made a Connect click look like the extension bar opening, and
    // closing the panel killed the OAuth session mid-flow.
    private var authSession: GeckoSession? = null
    private var authRoot: FrameLayout? = null
    private var authCanGoBack = false
    private var accountUuid: String = "default"
    private var pendingConnect = false
    private var connectInMainSession = false
    // Connector flow (detected click -> choice -> phone browser/native
    // app/in-app -> return -> server-verified status).
    private var connectSlug = ""
    private var connectLabel = ""
    private var connectIntentAtMs = 0L
    private var connectDialogShowing = false
    private var inAppConnectUri: String? = null
    private var externalPending: AccountSessionCoordinator.PendingExternalAuth? = null
    private var externalLeftApp = false
    private var pausedOnce = false
    private var returnUrl = "https://muse.ai"
    private var currentUrl = ""
    private var bannerRoot: LinearLayout? = null
    private var verifySeq = 0
    private val verifyRunnables = mutableListOf<Runnable>()
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var probeRequestId = 0
    private val probeCallbacks = HashMap<Int, (String, String) -> Unit>()
    private val diagLines = mutableListOf<String>()
    @Volatile private var destroyed = false

    /**
     * Action registry: default action (session == null in
     * onBrowserAction/onPageAction) kept apart from the override for
     * THIS account tab session, merged with withDefault() at click
     * time. The old single map ignored the session parameter, so a
     * tab-specific override (or another session's action) silently
     * replaced the default and vice versa.
     */
    private class ActionState {
        var defaultBrowser: WebExtension.Action? = null
        var sessionBrowser: WebExtension.Action? = null
        var defaultPage: WebExtension.Action? = null
        var sessionPage: WebExtension.Action? = null

        fun effective(): WebExtension.Action? {
            val browser = sessionBrowser?.let { override ->
                defaultBrowser?.let { override.withDefault(it) } ?: override
            } ?: defaultBrowser
            if (browser != null) return browser
            return sessionPage?.let { override ->
                defaultPage?.let { override.withDefault(it) } ?: override
            } ?: defaultPage
        }
    }

    private val actionStates = LinkedHashMap<String, ActionState>()
    private val extensionsById = LinkedHashMap<String, WebExtension>()
    // Extension instances that already carry our (single, shared)
    // delegates; attach is idempotent instead of minting a fresh
    // delegate object on every panel open / refresh.
    private val delegateAttachedIds = HashSet<String>()
    // Popup/options panel state. Generation invalidates watchdog and
    // progress callbacks belonging to a replaced/closed popup.
    private var popupExtensionId: String? = null
    private var popupIsOptions = false
    private var popupLoaded = false
    private var popupGeneration = 0
    private var popupProgress: ProgressBar? = null
    private var popupErrorBar: LinearLayout? = null
    private var popupErrorText: TextView? = null
    private var popupWatchdog: Runnable? = null
    // Pending action click awaiting onTogglePopup/onOpenPopup.
    private var pendingClickExtensionId: String? = null
    private var pendingClickWatchdog: Runnable? = null
    // Panel list generation: async list/toggle/install callbacks for
    // a superseded panel must not render into (or toast over) a new one.
    private var panelGeneration = 0
    // Android runtime-permission request in flight (Gecko callback).
    private var androidPermissionCallback:
        GeckoSession.PermissionDelegate.Callback? = null
    private var androidPermissionNames: Array<String> = emptyArray()
    private var canGoBack = false
    private var allowedHosts: List<String> = emptyList()
    private var entryHost: String = ""
    private var authOverlayIsConnect = true
    private var lastProxyUrl: String? = null
    private var lastInitScript: String? = null
    private var lastFakeLocationJson: String? = null
    private var backButton: Button? = null
    private var puzzleButton: ImageButton? = null
    private var filePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var fileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uuid = intent.getStringExtra(EXTRA_UUID) ?: "default"
        accountUuid = uuid
        val rawEntryUrl = intent.getStringExtra(EXTRA_ENTRY_URL)
            ?: intent.data?.getQueryParameter("url")
            ?: "https://muse.ai"
        val entryUrl = if (rawEntryUrl.startsWith("https://") || rawEntryUrl.startsWith("http://")) {
            rawEntryUrl
        } else {
            "https://muse.ai"
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(stageBg)
        }
        root.addView(buildToolbar())
        val content = FrameLayout(this)
        contentRoot = content
        geckoView = GeckoView(this)
        content.addView(geckoView, FrameLayout.LayoutParams(-1, -1))
        panelRoot = FrameLayout(this).apply { visibility = View.GONE }
        content.addView(panelRoot, FrameLayout.LayoutParams(-1, -1))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        // Same inset handling as the WebView fallback: edge-to-edge
        // with our own padding for status/nav bars, display cutout
        // and the IME, so the site's bottom bar is never covered by
        // the navigation bar or keyboard. SOFT_INPUT_ADJUST_NOTHING
        // keeps the IME height counted exactly once (here).
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setSoftInputMode(
            android.view.WindowManager.LayoutParams
                .SOFT_INPUT_ADJUST_NOTHING,
        )
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val navBars = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars(),
            )
            val topInset = sysBars.top.coerceIn(0, dp(80))
            val leftInset = sysBars.left.coerceIn(0, dp(80))
            val rightInset = sysBars.right.coerceIn(0, dp(80))
            val navBottom = navBars.bottom.coerceIn(0, dp(80))
            val maxIme = if (view.height > 0) (view.height * 3) / 5 else dp(400)
            val imeBottom = if (imeVisible) ime.bottom.coerceIn(0, maxIme) else 0
            view.setPadding(
                leftInset,
                topInset,
                rightInset,
                maxOf(navBottom, imeBottom),
            )
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)

        GeckoSpike.bridgeMessageHandler = { raw -> onBridgeMessage(raw) }
        GeckoSpike.ensureConnectorBridge(this)
        GeckoSpike.ensureFakeLocation(this)
        // After the runtime exists: proxy prefs and the fake-location
        // profile are applied before the entry page loads below.
        applyAccountExtras(intent, entryUrl)
        externalPending = AccountSessionCoordinator
            .loadPendingExternalAuth(applicationContext, accountUuid)
        externalPending?.let {
            connectSlug = it.connectorSlug
            connectLabel = it.connectorLabel
            returnUrl = it.returnUrl.ifBlank { returnUrl }
        }
        GeckoSpike.registerPromptActivity(this)
        GeckoSpike.registerAccountActivity(this)
        GeckoSpike.permissionPrompt = { extension, permissions, origins, dataCollection ->
            promptInstall(extension, permissions, origins, dataCollection)
        }
        GeckoSpike.optionalPrompt = { extension, permissions, origins, dataCollection ->
            promptOptional(extension, permissions, origins, dataCollection)
        }

        try {
            val settings = GeckoSessionSettings.Builder()
                .contextId("account-$uuid")
                .usePrivateMode(false)
                .build()
            val created = GeckoSession(settings)
            session = created
            wireSession(created)
            created.open(GeckoSpike.runtime(this))
            geckoView.setSession(created)
            GeckoSpike.runtime(this).webExtensionController.setTabActive(created, true)
            refreshExtensionDelegates()
            created.loadUri(entryUrl)
        } catch (t: Throwable) {
            // Never a blank screen: explain and offer the WebView fallback,
            // whose spec the plugin already registered with the coordinator.
            showGeckoFailure(t)
        }
    }

    /** Allowed hosts, fake-location profile and proxy for this account,
     * forwarded from the same spec the WebView fallback receives. */
    private fun applyAccountExtras(source: Intent, entryUrl: String) {
        allowedHosts = source.getStringArrayListExtra("gecko_allowed_hosts")
            ?.toList() ?: allowedHosts
        entryHost = runCatching { Uri.parse(entryUrl).host?.lowercase() }
            .getOrNull() ?: entryHost
        val proxyUrl = source.getStringExtra("gecko_proxy_url")
        if (source.hasExtra("gecko_proxy_url")) {
            lastProxyUrl = proxyUrl
            val appliedCleanly = GeckoSpike.applyAccountProxy(proxyUrl)
            if (!appliedCleanly && !proxyUrl.isNullOrBlank()) {
                diag("proxy-applied-with-auth-userinfo")
            }
        }
        if (source.hasExtra("gecko_init_script") ||
            source.hasExtra("gecko_fake_location_json")
        ) {
            lastInitScript = source.getStringExtra("gecko_init_script")
            lastFakeLocationJson =
                source.getStringExtra("gecko_fake_location_json")
            GeckoSpike.sendFakeLocationProfile(
                lastInitScript,
                lastFakeLocationJson,
            )
        }
    }

    /** Stroke puzzle icon (same path as the manager UI), not an emoji. */
    private fun puzzleDrawable(): android.graphics.drawable.Drawable {
        val path = PathParser.createPathFromPathData(
            "M14 3v3.5a2.5 2.5 0 1 0 2.5 2.5H20v5h-3.5a2.5 2.5 0 1 0 -2.5 2.5V20h-5v-3.5a2.5 2.5 0 1 0 -2.5 -2.5H3v-5h3.5A2.5 2.5 0 1 0 9 6.5V3z",
        )
        val color = textMain
        return object : android.graphics.drawable.Drawable() {
            private val paint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG,
            ).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.9f
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
                this.color = color
            }

            override fun draw(canvas: android.graphics.Canvas) {
                val scale = minOf(bounds.width(), bounds.height()) / 24f
                canvas.save()
                canvas.translate(
                    bounds.left + (bounds.width() - 24f * scale) / 2f,
                    bounds.top + (bounds.height() - 24f * scale) / 2f,
                )
                canvas.scale(scale, scale)
                paint.strokeWidth = 1.9f
                canvas.drawPath(path, paint)
                canvas.restore()
            }

            override fun setAlpha(alpha: Int) {
                paint.alpha = alpha
            }

            override fun setColorFilter(
                colorFilter: android.graphics.ColorFilter?,
            ) {
                paint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int =
                android.graphics.PixelFormat.TRANSLUCENT
        }
    }

    private fun showGeckoFailure(error: Throwable) {
        if (destroyed || isFinishing || isDestroyed) return
        runOnUiThread {
            if (destroyed || isFinishing || isDestroyed) return@runOnUiThread
            runCatching {
        AlertDialog.Builder(this)
            .setTitle("Browser GeckoView gagal start")
            .setMessage(
                "Akun tetap bisa dibuka dengan browser cadangan (WebView).\n\n" +
                    "Penyebab: ${error.message ?: error.javaClass.simpleName}",
            )
            .setPositiveButton("Buka browser cadangan") { _, _ ->
                startActivity(
                    Intent(this, AccountWebActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                finish()
            }
            .setNegativeButton("Tutup") { _, _ -> finish() }
            .setCancelable(false)
            .show()
            }
        }
    }

    /** OAuth deep-link callback returned to this account browser. */
    fun onOAuthCallbackReturn() {
        runOnUiThread {
            if (destroyed || isFinishing || isDestroyed) return@runOnUiThread
            diag("return-callback")
            externalLeftApp = true
            if (externalPending != null) {
                checkExternalReturn()
            } else {
                finishConnectReturn()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pausedOnce = true
        if (externalPending != null) externalLeftApp = true
    }

    override fun onResume() {
        super.onResume()
        if (destroyed || isFinishing || isDestroyed) return
        // Proxy prefs/profile are runtime-global: re-apply this
        // account's when returning from another account or a Custom
        // Tab, in case they were cleared/overwritten meanwhile.
        if (session != null) {
            GeckoSpike.applyAccountProxy(lastProxyUrl)
            if (lastInitScript != null || lastFakeLocationJson != null) {
                GeckoSpike.sendFakeLocationProfile(
                    lastInitScript,
                    lastFakeLocationJson,
                )
            }
        }
        // Return from phone browser / native app: pending record is
        // per-account and survives process death; verify from server.
        if (externalPending == null) {
            externalPending = AccountSessionCoordinator
                .loadPendingExternalAuth(applicationContext, accountUuid)
        }
        val pending = externalPending ?: return
        if (pausedOnce && externalLeftApp &&
            System.currentTimeMillis() - pending.launchedAtMs > 3_000L
        ) {
            checkExternalReturn()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val scheme = intent.data?.scheme?.lowercase()
        if (scheme == "musemultiapp" || scheme == "hark-desktop" ||
            scheme == "cue" || scheme == "cuedev"
        ) {
            // Callback for this account: stay in the account browser.
            finishConnectReturn()
            return
        }
        val newUuid = intent.getStringExtra(EXTRA_UUID)
        if (!newUuid.isNullOrBlank() && newUuid != accountUuid) {
            // A different account must never reuse this session/context:
            // recreate the activity with the new account's intent.
            setIntent(intent)
            recreate()
            return
        }
        val entry = intent.getStringExtra(EXTRA_ENTRY_URL)?.takeIf {
            it.startsWith("https://") || it.startsWith("http://")
        }
        if (entry != null) applyAccountExtras(intent, entry)
        entry?.let { session?.loadUri(it) }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // Source-app palette (src/styles.css :root / [data-theme=dark]) and
    // font stack (-apple-system -> Android sans-serif), so the account
    // browser bar matches the manager instead of stock white/grey.
    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    private val railBg get() = Color.parseColor(if (dark) "#111622" else "#F2F5FA")
    private val listBg get() = Color.parseColor(if (dark) "#151B28" else "#FFFFFF")
    private val stageBg get() = Color.parseColor(if (dark) "#0F141F" else "#F7F9FC")
    private val borderColor get() = Color.parseColor(if (dark) "#252F44" else "#E6EBF2")
    private val borderStrong get() = Color.parseColor(if (dark) "#33415C" else "#D0DAE7")
    private val textMain get() = Color.parseColor(if (dark) "#F1F5F9" else "#111827")
    private val textSub get() = Color.parseColor(if (dark) "#94A3B8" else "#64748B")
    private val primary get() = Color.parseColor(if (dark) "#3B82F6" else "#0064E0")

    private fun rounded(fill: Int, stroke: Int, radiusDp: Int = 8): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(radiusDp).toFloat()
        }

    /** Source .btn geometry: 8dp radius, 1px border-strong, list-bg fill,
     * text-main, medium weight — scaled to a 44dp touch target. */
    private fun sourceButton(label: String, primaryStyle: Boolean = false): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (primaryStyle) Color.WHITE else textMain)
            background = rounded(if (primaryStyle) primary else listBg, borderStrong)
            stateListAnimator = null
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(12), 0, dp(12), 0)
        }

    private fun sourceText(label: String, size: Float, color: Int, medium: Boolean = false) =
        TextView(this).apply {
            text = label
            textSize = size
            setTextColor(color)
            typeface = if (medium) {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            } else {
                Typeface.SANS_SERIF
            }
        }

    private fun buildToolbar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(railBg)
        }
        val back = sourceButton("\u2190").apply {
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            contentDescription = "Kembali ke daftar akun"
            setOnClickListener {
                when {
                    authRoot != null && authCanGoBack -> authSession?.goBack()
                    authRoot != null && authOverlayIsConnect ->
                        finishConnectReturn()
                    authRoot != null -> closeAuthOverlay(closeSession = true)
                    canGoBack -> session?.goBack()
                    else -> finish()
                }
            }
        }
        backButton = back
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        }
        val puzzle = ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            contentDescription = "Ekstensi"
            background = rounded(listBg, borderStrong)
            stateListAnimator = null
            setImageDrawable(puzzleDrawable())
            setPadding(dp(10), dp(10), dp(10), dp(10))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                if (authRoot == null) showExtensionPanel()
            }
        }
        puzzleButton = puzzle
        val refresh = sourceButton("Refresh").apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                marginStart = dp(8)
            }
            setOnClickListener {
                // Reload the topmost visible session, not always main.
                (authSession ?: popupSession ?: session)?.reload()
            }
        }
        bar.addView(back); bar.addView(spacer); bar.addView(puzzle); bar.addView(refresh)
        return bar
    }

    private fun wireSession(target: GeckoSession, isAuthChild: Boolean = false) {
        target.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                when (session) {
                    this@GeckoAccountActivity.session -> {
                        this@GeckoAccountActivity.canGoBack = canGoBack
                        runOnUiThread {
                            backButton?.contentDescription = if (canGoBack) {
                                "Kembali ke halaman sebelumnya"
                            } else {
                                "Kembali ke daftar akun"
                            }
                        }
                    }
                    authSession -> authCanGoBack = canGoBack
                }
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return
                if (session === this@GeckoAccountActivity.session) {
                    currentUrl = url
                }
                if (AccountSessionCoordinator.isConnectorConnectUrl(uri) ||
                    (pendingConnect && AccountSessionCoordinator.isOAuthFlowUrl(uri))
                ) {
                    pendingConnect = true
                    if (session === this@GeckoAccountActivity.session) {
                        connectInMainSession = true
                    }
                    return
                }
                if (!pendingConnect) return
                val host = uri.host?.lowercase() ?: return
                val backOnMeta = host == "muse.ai" || host.endsWith(".muse.ai") ||
                    host == "agent.meta.ai" || host.endsWith(".meta.ai")
                if (backOnMeta &&
                    !AccountSessionCoordinator.isConnectorConnectUrl(uri) &&
                    !AccountSessionCoordinator.isOAuthFlowUrl(uri)
                ) {
                    // Provider callback landed back on Meta: authorization
                    // finished server-side. Close the auth overlay and
                    // reload the account page once so the connector card
                    // shows the server-verified status (never invented).
                    runOnUiThread { finishConnectReturn() }
                }
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String,
            ): GeckoResult<GeckoSession>? {
                val target = runCatching { Uri.parse(uri) }.getOrNull()
                val intentArmed = System.currentTimeMillis() -
                    connectIntentAtMs in 0..30_000L
                // OAuth popups commonly start as about:blank and are
                // navigated by the page afterwards. Treating that blank
                // child as a plain page left a grey empty overlay and
                // the real connect URL was then rejected/externalised.
                val isBlankPopup = uri.isBlank() || uri == "about:blank"
                val isAuthFlow = (isBlankPopup && (intentArmed || pendingConnect)) ||
                    (target != null &&
                    (AccountSessionCoordinator.isConnectorConnectUrl(target) ||
                        AccountSessionCoordinator.isStrongOAuthUrl(target) ||
                        ((pendingConnect || intentArmed) &&
                            AccountSessionCoordinator.isOAuthFlowUrl(target))))
                if (!isAuthFlow && !intentArmed && target != null &&
                    (target.scheme == "https" || target.scheme == "http") &&
                    !isAccountHost(target)
                ) {
                    // Ordinary external link (target=_blank in chat):
                    // system browser/Custom Tab; the chat stays put.
                    runOnUiThread { openExternalLink(target) }
                    return null
                }
                // window.open: child session in the same account
                // context. Only a real auth/connect flow gets the
                // connect overlay treatment; other same-account pages
                // get a plain overlay that closes back to the chat.
                if (isAuthFlow) pendingConnect = true
                val child = GeckoSession(
                    GeckoSessionSettings.Builder()
                        .contextId("account-$accountUuid")
                        .usePrivateMode(false)
                        .build(),
                )
                wireSession(child, isAuthChild = isAuthFlow)
                child.open(GeckoSpike.runtime(this@GeckoAccountActivity))
                runOnUiThread {
                    showAuthOverlay(
                        child,
                        title = if (isAuthFlow) "Hubungkan akun" else "Halaman akun",
                        isConnect = isAuthFlow,
                    )
                }
                return GeckoResult.fromValue(child)
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny>? {
                val uri = Uri.parse(request.uri)
                val scheme = uri.scheme?.lowercase()
                when (scheme) {
                    // Extension popup/options pages load from
                    // moz-extension:// (and Gecko internal resource:// /
                    // chrome://). Denying these left the popup panel
                    // grey/empty with "link cannot be opened" toast.
                    "moz-extension", "resource", "chrome", "jar",
                    "view-source" ->
                        return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                    "http", "https", "about", "data", "blob" -> {
                        val isConnect =
                            AccountSessionCoordinator.isConnectorConnectUrl(uri)
                        val intentArmed = System.currentTimeMillis() -
                            connectIntentAtMs in 0..30_000L
                        val isStrongOAuth =
                            AccountSessionCoordinator.isStrongOAuthUrl(uri) &&
                                (intentArmed || pendingConnect)
                        if ((isConnect || isStrongOAuth) &&
                            request.uri != inAppConnectUri
                        ) {
                            // Detected Connect: offer phone browser /
                            // native app / in-app instead of silently
                            // loading it here (Google rejects embedded
                            // sign-in; phone accounts live outside).
                            diag("detect-load slug=" +
                                AccountSessionCoordinator.connectorSlugFor(uri) +
                                " host=" + (uri.host ?: "") + " path=" +
                                pathTemplate(uri.path.orEmpty()))
                            runOnUiThread {
                                showConnectChoice(uri, session)
                            }
                            return GeckoResult.fromValue(AllowOrDeny.DENY)
                        }
                        if (isConnect || (pendingConnect &&
                                AccountSessionCoordinator.isOAuthFlowUrl(uri))
                        ) {
                            pendingConnect = true
                            if (session === this@GeckoAccountActivity.session) {
                                connectInMainSession = true
                            }
                        }
                        if (intentArmed && !pendingConnect &&
                            session === this@GeckoAccountActivity.session &&
                            !isAccountHost(uri) &&
                            (uri.scheme == "https" || uri.scheme == "http")
                        ) {
                            // Connect click armed, then the page navigates
                            // to a provider/start host we do not recognise
                            // as OAuth-shaped: still a connect flow, offer
                            // the choice instead of dumping it into a
                            // Custom Tab (which showed about:blank).
                            runOnUiThread { showConnectChoice(uri, session) }
                            return GeckoResult.fromValue(AllowOrDeny.DENY)
                        }
                        if (!pendingConnect && !isAuthChild &&
                            session === this@GeckoAccountActivity.session &&
                            request.hasUserGesture && !isAccountHost(uri)
                        ) {
                            // Ordinary external link tapped in chat:
                            // open in the system browser/Custom Tab so
                            // the account chat is not navigated away.
                            // Gesture-less loads (redirects, scripts)
                            // stay inside so flows never break.
                            runOnUiThread { openExternalLink(uri) }
                            return GeckoResult.fromValue(AllowOrDeny.DENY)
                        }
                        return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                    }
                    // Own OAuth callback schemes: finish here, in the
                    // account browser. ACTION_VIEW on these used to land
                    // in OAuthCallbackActivity, which fell through to the
                    // launcher and dumped the user on the main menu.
                    "musemultiapp", "hark-desktop", "cue", "cuedev" -> {
                        runOnUiThread { finishConnectReturn() }
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    "intent" -> {
                        val fallback = runCatching {
                            Intent.parseUri(request.uri, Intent.URI_INTENT_SCHEME)
                                .getStringExtra("browser_fallback_url")
                        }.getOrNull()
                        if (!fallback.isNullOrBlank() &&
                            (fallback.startsWith("https://") ||
                                fallback.startsWith("http://"))
                        ) {
                            session.loadUri(fallback)
                        } else {
                            toast("Link aplikasi ini tidak bisa dibuka di browser akun.")
                        }
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    "mailto", "tel", "sms" -> {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    else -> {
                        // Unknown external scheme: stay in the account
                        // browser instead of exiting to another app/menu.
                        toast("Link ini tidak bisa dibuka di browser akun.")
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                }
            }
        }
        target.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                download(response)
            }

            override fun onCloseRequest(session: GeckoSession) {
                when (session) {
                    authSession -> runOnUiThread {
                        if (authOverlayIsConnect) {
                            finishConnectReturn()
                        } else {
                            closeAuthOverlay(closeSession = true)
                        }
                    }
                    popupSession -> runOnUiThread { closePopupPanel() }
                    // Main account session: ignore window.close so a
                    // connect page cannot close the account browser.
                }
            }

            override fun onCrash(session: GeckoSession) {
                if (session === authSession) {
                    runOnUiThread { finishConnectReturn() }
                } else if (session === this@GeckoAccountActivity.session) {
                    showGeckoFailure(IllegalStateException("Proses browser GeckoView crash"))
                }
            }
        }
        target.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onFilePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.FilePrompt,
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? {
                filePrompt = prompt
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                fileResult = result
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = prompt.mimeTypes?.firstOrNull() ?: "*/*"
                    if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                try {
                    startActivityForResult(intent, REQ_FILE_UPLOAD)
                } catch (t: Throwable) {
                    // Invalid mime type from the page must not crash the browser.
                    intent.type = "*/*"
                    try {
                        startActivityForResult(intent, REQ_FILE_UPLOAD)
                    } catch (_: Throwable) {
                        filePrompt = null; fileResult = null
                        return GeckoResult.fromValue(prompt.dismiss())
                    }
                }
                return result
            }
        }
        // Permission delegate on EVERY session (main, popup, options,
        // auth child). Without it GeckoView never answers geolocation
        // / notification / camera requests: a popup asking for
        // location (e.g. Urban VPN) spun forever waiting for a
        // decision nobody was asked to make.
        target.permissionDelegate = permissionDelegate
        // Progress delegate drives the popup spinner + watchdog; it
        // only acts on the session currently shown as the popup.
        target.progressDelegate = progressDelegate
    }

    private val progressDelegate = object : GeckoSession.ProgressDelegate {
        override fun onPageStart(session: GeckoSession, url: String) {
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed) return@runOnUiThread
                if (session !== popupSession) return@runOnUiThread
                popupLoaded = false
                popupProgress?.visibility = View.VISIBLE
                hidePopupError()
                // Capture the real popup path from the URL Gecko
                // actually loads (moz-extension://<uuid>/popup.html).
                val extId = popupExtensionId
                if (extId != null && !popupIsOptions) {
                    val uri = runCatching { Uri.parse(url) }.getOrNull()
                    if (uri?.scheme == "moz-extension") {
                        GeckoSpike.recordPopupOpened(
                            this@GeckoAccountActivity, extId, uri.path,
                        )
                    }
                }
                armPopupWatchdog()
            }
        }

        override fun onProgressChange(session: GeckoSession, progress: Int) {
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed) return@runOnUiThread
                if (session !== popupSession) return@runOnUiThread
                popupProgress?.visibility =
                    if (progress in 1..99) View.VISIBLE else View.GONE
            }
        }

        override fun onPageStop(session: GeckoSession, success: Boolean) {
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed) return@runOnUiThread
                if (session !== popupSession) return@runOnUiThread
                popupProgress?.visibility = View.GONE
                cancelPopupWatchdog()
                if (success) {
                    popupLoaded = true
                    hidePopupError()
                } else {
                    popupLoaded = false
                    showPopupError(
                        "Popup gagal dimuat. Coba Muat ulang" +
                            if (popupOptionsAvailable()) {
                                ", atau buka Options."
                            } else {
                                "."
                            },
                    )
                }
            }
        }
    }

    private val permissionDelegate =
        object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission,
            ): GeckoResult<Int> {
                val allow = GeckoSession.PermissionDelegate
                    .ContentPermission.VALUE_ALLOW
                val deny = GeckoSession.PermissionDelegate
                    .ContentPermission.VALUE_DENY
                // Harmless, non-identifying permissions are granted
                // without a prompt (autoplay/storage would otherwise
                // prompt on every page); anything that identifies the
                // user or device asks first.
                when (perm.permission) {
                    GeckoSession.PermissionDelegate
                        .PERMISSION_AUTOPLAY_INAUDIBLE,
                    GeckoSession.PermissionDelegate
                        .PERMISSION_AUTOPLAY_AUDIBLE,
                    GeckoSession.PermissionDelegate
                        .PERMISSION_PERSISTENT_STORAGE,
                    GeckoSession.PermissionDelegate
                        .PERMISSION_MEDIA_KEY_SYSTEM_ACCESS,
                    -> return GeckoResult.fromValue(allow)
                }
                if (destroyed || isFinishing || isDestroyed) {
                    return GeckoResult.fromValue(deny)
                }
                val result = GeckoResult<Int>()
                val label = when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION ->
                        "mengakses lokasi perangkat"
                    GeckoSession.PermissionDelegate
                        .PERMISSION_DESKTOP_NOTIFICATION ->
                        "menampilkan notifikasi"
                    GeckoSession.PermissionDelegate.PERMISSION_XR ->
                        "mengakses perangkat XR/VR"
                    GeckoSession.PermissionDelegate
                        .PERMISSION_STORAGE_ACCESS ->
                        "mengakses cookie/storage lintas situs"
                    GeckoSession.PermissionDelegate.PERMISSION_TRACKING ->
                        "melacak aktivitas di situs ini"
                    else -> "meminta izin khusus (${perm.permission})"
                }
                val origin = perm.uri?.takeIf { it.isNotBlank() }
                    ?.let { uri ->
                        // moz-extension://<uuid>/... means nothing to
                        // the user; name the extension instead.
                        if (uri.startsWith("moz-extension://")) {
                            popupExtensionId
                                ?.let { extensionsById[it] }
                                ?.metaData?.name
                                ?: "Ekstensi ini"
                        } else {
                            uri
                        }
                    }
                    ?: "Halaman ini"
                runOnUiThread {
                    if (destroyed || isFinishing || isDestroyed) {
                        result.complete(deny)
                        return@runOnUiThread
                    }
                    val shown = runCatching {
                        AlertDialog.Builder(this@GeckoAccountActivity)
                            .setTitle("Izinkan akses?")
                            .setMessage("$origin ingin $label.")
                            .setPositiveButton("Izinkan") { _, _ ->
                                result.complete(allow)
                            }
                            .setNegativeButton("Tolak") { _, _ ->
                                result.complete(deny)
                            }
                            .setOnCancelListener { result.complete(deny) }
                            .show()
                    }.isSuccess
                    if (!shown) result.complete(deny)
                }
                return result
            }

            override fun onAndroidPermissionsRequest(
                session: GeckoSession,
                permissions: Array<out String>?,
                callback: GeckoSession.PermissionDelegate.Callback,
            ) {
                val requested = permissions?.filter { it.isNotBlank() }
                    ?.toTypedArray() ?: emptyArray()
                if (requested.isEmpty() || destroyed || isDestroyed) {
                    if (requested.isEmpty()) callback.grant()
                    else callback.reject()
                    return
                }
                val missing = requested.filter {
                    checkSelfPermission(it) !=
                        PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    callback.grant()
                    return
                }
                runOnUiThread {
                    if (destroyed || isFinishing || isDestroyed ||
                        androidPermissionCallback != null
                    ) {
                        // One system dialog at a time; a concurrent
                        // request is rejected, never left hanging.
                        callback.reject()
                        return@runOnUiThread
                    }
                    androidPermissionCallback = callback
                    androidPermissionNames = requested
                    runCatching {
                        requestPermissions(
                            missing.toTypedArray(),
                            REQ_ANDROID_PERMISSIONS,
                        )
                    }.onFailure {
                        androidPermissionCallback = null
                        androidPermissionNames = emptyArray()
                        callback.reject()
                    }
                }
            }

            override fun onMediaPermissionRequest(
                session: GeckoSession,
                uri: String,
                video: Array<out GeckoSession.PermissionDelegate
                    .MediaSource>?,
                audio: Array<out GeckoSession.PermissionDelegate
                    .MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback,
            ) {
                val videoSource = video?.firstOrNull()
                val audioSource = audio?.firstOrNull()
                if ((videoSource == null && audioSource == null) ||
                    destroyed || isFinishing || isDestroyed
                ) {
                    callback.reject()
                    return
                }
                val what = when {
                    videoSource != null && audioSource != null ->
                        "kamera dan mikrofon"
                    videoSource != null -> "kamera"
                    else -> "mikrofon"
                }
                runOnUiThread {
                    if (destroyed || isFinishing || isDestroyed) {
                        callback.reject()
                        return@runOnUiThread
                    }
                    val shown = runCatching {
                        AlertDialog.Builder(this@GeckoAccountActivity)
                            .setTitle("Izinkan akses?")
                            .setMessage(
                                "$uri ingin mengakses $what.",
                            )
                            .setPositiveButton("Izinkan") { _, _ ->
                                callback.grant(videoSource, audioSource)
                            }
                            .setNegativeButton("Tolak") { _, _ ->
                                callback.reject()
                            }
                            .setOnCancelListener { callback.reject() }
                            .show()
                    }.isSuccess
                    if (!shown) callback.reject()
                }
            }
        }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_ANDROID_PERMISSIONS) return
        val callback = androidPermissionCallback ?: return
        androidPermissionCallback = null
        androidPermissionNames = emptyArray()
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (granted && !destroyed) callback.grant() else callback.reject()
    }

    /** Hosts that belong to this account and stay in the browser. */
    private fun isAccountHost(uri: Uri): Boolean {
        val host = uri.host?.lowercase() ?: return false
        if (host == entryHost || host.endsWith(".$entryHost")) return true
        if (AccountSessionCoordinator.hostMatchesAllowed(uri, allowedHosts)) {
            return true
        }
        return AccountSessionCoordinator.isEmbeddedWidgetHost(uri)
    }

    /** Plain external link: Custom Tab / system browser, no auth state. */
    private fun openExternalLink(uri: Uri) {
        if (destroyed || isFinishing || isDestroyed) return
        if ((uri.scheme != "https" && uri.scheme != "http") ||
            uri.host.isNullOrBlank()
        ) {
            // Never hand about:blank / empty URLs to the phone browser:
            // it opens a blank, unclickable Custom Tab.
            diag("external-rejected scheme=" + (uri.scheme ?: ""))
            toast("Link ini tidak valid untuk dibuka di browser HP.")
            return
        }
        val customTabPkg = runCatching {
            CustomTabsClient.getPackageName(this, null)
        }.getOrNull()
        if (!customTabPkg.isNullOrBlank()) {
            try {
                val tab = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                    .setInstantAppsEnabled(false)
                    .build()
                // Do not pin the package: a pinned non-default browser
                // can open the Custom Tab at about:blank.
                tab.launchUrl(this, uri)
                return
            } catch (_: Throwable) {
                // fall through to ACTION_VIEW
            }
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, uri)
                    .addCategory(Intent.CATEGORY_BROWSABLE),
            )
        } catch (_: Throwable) {
            toast("Tidak ada browser untuk membuka link ini.")
        }
    }

    private fun download(response: WebResponse) {
        if (!response.uri.startsWith("http://") && !response.uri.startsWith("https://")) {
            toast("Unduhan jenis ini belum didukung di browser GeckoView.")
            return
        }
        try {
            val request = DownloadManager.Request(Uri.parse(response.uri))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    (Uri.parse(response.uri).lastPathSegment ?: "download").replace(Regex("[^A-Za-z0-9._-]"), "_"),
                )
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            toast("Unduhan dimulai / Download started")
        } catch (t: Throwable) {
            toast("Unduhan gagal: ${t.message}")
        }
    }

    // ---- Connect/OAuth overlay (full-screen, not extension panel) ----

    private fun showAuthOverlay(
        child: GeckoSession,
        title: String = "Hubungkan akun",
        isConnect: Boolean = true,
    ) {
        if (destroyed || isFinishing || isDestroyed) return
        closeAuthOverlay(closeSession = true)
        closePopupPanel()
        authSession = child
        authOverlayIsConnect = isConnect
        authCanGoBack = false
        puzzleButton?.isEnabled = false
        puzzleButton?.alpha = 0.4f
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(stageBg)
            isClickable = true
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(8), dp(6))
            setBackgroundColor(railBg)
        }
        header.addView(sourceText(title, 15f, textMain, medium = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            gravity = Gravity.CENTER_VERTICAL
        })
        header.addView(sourceButton("\u2715").apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            contentDescription = "Tutup dan kembali ke akun"
            setOnClickListener {
                if (authOverlayIsConnect) {
                    finishConnectReturn()
                } else {
                    closeAuthOverlay(closeSession = true)
                }
            }
        })
        column.addView(header)
        val view = GeckoView(this)
        view.setSession(child)
        column.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(column, FrameLayout.LayoutParams(-1, -1))
        authRoot = overlay
        contentRoot.addView(overlay, FrameLayout.LayoutParams(-1, -1))
    }

    private fun closeAuthOverlay(closeSession: Boolean) {
        authRoot?.let { contentRoot.removeView(it) }
        authRoot = null
        authOverlayIsConnect = true
        puzzleButton?.isEnabled = true
        puzzleButton?.alpha = 1f
        val closing = authSession
        authSession = null
        authCanGoBack = false
        if (closeSession && closing != null) {
            // Post the close: closing a session synchronously inside its
            // own delegate callback (window.close / redirect) can crash.
            contentRoot.post { runCatching { closing.close() } }
        }
    }

    /** Connect finished or was dismissed: return to the account page and
     * reload it once so connector status comes from the server. */
    private fun finishConnectReturn() {
        if (destroyed || isFinishing || isDestroyed) return
        val hadAuth = authSession != null
        val wasPending = pendingConnect
        closeAuthOverlay(closeSession = true)
        pendingConnect = false
        inAppConnectUri = null
        if (hadAuth || wasPending) {
            if (!connectInMainSession) session?.reload()
            connectInMainSession = false
            if (connectSlug.isNotEmpty()) {
                showBanner(
                    "Kembali ke akun \u2014 memeriksa status $connectLabel di akun ini\u2026",
                    isError = false, showCheck = false, showRetry = false,
                )
                scheduleVerification()
            } else {
                toast("Kembali ke akun \u2014 status konektor diperbarui dari server.")
            }
        }
    }

    // ---- Extension panel (small, top-right) ----

    private fun showExtensionPanel() {
        if (destroyed || isFinishing || isDestroyed) return
        closePopupPanel()
        val generation = ++panelGeneration
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(listBg, borderColor, 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            elevation = dp(8).toFloat()
        }
        panel.addView(sourceText("Ekstensi", 15f, textMain, medium = true))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val maxListHeight = (
            resources.displayMetrics.heightPixels * 0.5f
            ).toInt().coerceAtLeast(dp(160))
        panel.addView(
            ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(-1, minOf(dp(360), maxListHeight)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            },
        )
        panel.addView(sourceButton("Pasang dari URL (AMO / Chrome / XPI)").apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(44))
            setOnClickListener { promptInstallFromUrl() }
        })
        panel.addView(sourceButton("Pasang file (.xpi/.zip/.crx)").apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) }
            setOnClickListener { pickExtensionFile() }
        })
        panel.addView(sourceButton("Tutup").apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) }
            setOnClickListener { closePopupPanel() }
        })
        showPanel(panel)
        // Loading state inside the panel itself: the async list used
        // to leave an empty panel (then only a toast on error), so a
        // slow/failed load looked like "no extensions".
        val loadingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        loadingRow.addView(ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        })
        loadingRow.addView(sourceText("Memuat ekstensi\u2026", 13f, textSub).apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                marginStart = dp(10)
            }
            gravity = Gravity.CENTER_VERTICAL
        })
        list.addView(loadingRow)

        GeckoSpike.installedExtensions(this).accept({ extensions ->
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed ||
                    generation != panelGeneration
                ) {
                    return@runOnUiThread
                }
                list.removeAllViews()
                val live = extensions.orEmpty()
                pruneStaleExtensions(live)
                if (live.isEmpty()) {
                    list.addView(sourceText("Belum ada ekstensi terpasang.", 13f, textSub))
                }
                live.forEach { extension ->
                    extensionsById[extension.id] = extension
                    attachActionDelegate(extension)
                    val name = extension.metaData.name ?: extension.id
                    val badge = actionStates[extension.id]?.effective()?.badgeText
                        ?: GeckoSpike.actionInfo(extension.id)?.badgeText
                    val enabled = extension.metaData.enabled
                    val optionsUrl = optionsUrlFor(extension)
                    val row = LinearLayout(this@GeckoAccountActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(-1, dp(44)).apply {
                            bottomMargin = dp(6)
                        }
                    }
                    row.addView(sourceButton(
                        (if (badge.isNullOrBlank()) name else "$name ($badge)") +
                            if (enabled) "" else " \u00B7 nonaktif",
                    ).apply {
                        gravity = Gravity.CENTER_VERTICAL or Gravity.START
                        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                        setOnClickListener { clickExtensionAction(extension) }
                    })
                    // Options gets its own button in the row: before,
                    // it was only reachable when the action click
                    // happened to fail over to it.
                    if (enabled && optionsUrl != null) {
                        row.addView(sourceButton("Options").apply {
                            layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                                marginStart = dp(6)
                            }
                            contentDescription = "Options $name"
                            setOnClickListener {
                                openExtensionPage(extension, optionsUrl)
                            }
                        })
                    }
                    row.addView(Switch(this@GeckoAccountActivity).apply {
                        isChecked = enabled
                        contentDescription = "Aktifkan $name"
                        layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                            marginStart = dp(8)
                        }
                        var revertingToggle = false
                        setOnCheckedChangeListener { toggle, checked ->
                            if (revertingToggle) {
                                // Programmatic revert after a failure.
                            } else {
                            toggle.isEnabled = false
                            GeckoSpike.setEnabled(
                                this@GeckoAccountActivity,
                                extension.id,
                                checked,
                            ) { result ->
                                runOnUiThread {
                                    if (destroyed || isFinishing ||
                                        isDestroyed
                                    ) {
                                        return@runOnUiThread
                                    }
                                    result.fold(
                                        onSuccess = {
                                            if (generation !=
                                                panelGeneration
                                            ) {
                                                // Panel was closed /
                                                // replaced meanwhile:
                                                // refresh state, do
                                                // not reopen it.
                                                refreshExtensionDelegates()
                                                return@fold
                                            }
                                            if (!checked) {
                                                // Disabled: its action
                                                // and any open popup
                                                // are stale immediately.
                                                actionStates.remove(
                                                    extension.id,
                                                )
                                                GeckoSpike.forgetAction(
                                                    extension.id,
                                                )
                                                if (popupExtensionId ==
                                                    extension.id
                                                ) {
                                                    closePopupPanel()
                                                }
                                            }
                                            toast(
                                                if (checked) {
                                                    "Ekstensi dinyalakan: $name"
                                                } else {
                                                    "Ekstensi dimatikan: $name"
                                                },
                                            )
                                            refreshExtensionDelegates()
                                            showExtensionPanel()
                                        },
                                        onFailure = { error ->
                                            revertingToggle = true
                                            toggle.isChecked = !checked
                                            revertingToggle = false
                                            toggle.isEnabled = true
                                            toast(
                                                "Gagal mengubah ekstensi: " +
                                                    GeckoSpike.describeError(error),
                                            )
                                        },
                                    )
                                }
                            }
                            }
                        }
                    })
                    list.addView(row)
                }
            }
        }, { error ->
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed ||
                    generation != panelGeneration
                ) {
                    return@runOnUiThread
                }
                // Error inside the panel, with retry — not just a
                // toast over an empty list.
                list.removeAllViews()
                list.addView(sourceText(
                    "Gagal memuat ekstensi: " +
                        GeckoSpike.describeError(error),
                    13f, textMain,
                ))
                list.addView(sourceButton("Coba lagi").apply {
                    layoutParams = LinearLayout.LayoutParams(-1, dp(44)).apply {
                        topMargin = dp(8)
                    }
                    setOnClickListener { showExtensionPanel() }
                })
            }
        })
    }

    /** Drop registry/delegate state for uninstalled/disabled extensions. */
    private fun pruneStaleExtensions(live: List<WebExtension>) {
        val liveIds = live.map { it.id }.toSet()
        extensionsById.keys.retainAll(liveIds)
        actionStates.keys.retainAll(liveIds)
        delegateAttachedIds.retainAll(liveIds)
        live.filter { !it.metaData.enabled }.forEach { extension ->
            actionStates.remove(extension.id)
            GeckoSpike.forgetAction(extension.id)
        }
    }

    private fun refreshExtensionDelegates() {
        GeckoSpike.installedExtensions(this).accept({ extensions ->
            if (destroyed || isFinishing || isDestroyed) return@accept
            val live = extensions.orEmpty()
            pruneStaleExtensions(live)
            live.forEach { extension ->
                extensionsById[extension.id] = extension
                attachActionDelegate(extension)
            }
        }, { })
    }

    /** Options URL from MetaData, or baseUrl + recorded manifest path. */
    private fun optionsUrlFor(extension: WebExtension): String? {
        extension.metaData.optionsPageUrl
            ?.takeIf { it.isNotBlank() }?.let { return it }
        val path = GeckoSpike.optionsPathFor(this, extension.id)
            ?: return null
        val base = extension.metaData.baseUrl
            ?.takeIf { it.isNotBlank() } ?: return null
        return base.trimEnd('/') + "/" + path.trimStart('/')
    }

    private fun popupOptionsAvailable(): Boolean {
        val extId = popupExtensionId ?: return false
        if (popupIsOptions) return false
        val extension = extensionsById[extId] ?: return false
        return optionsUrlFor(extension) != null
    }

    /**
     * Row tap: click the effective action (session override merged
     * over default) and watch for the popup. If Gecko/extension
     * never calls onTogglePopup/onOpenPopup (background dead, no
     * default_popup, delegate race), fall back to Options or an
     * honest error instead of the old silent nothing.
     */
    private fun clickExtensionAction(extension: WebExtension) {
        if (destroyed || isFinishing || isDestroyed) return
        val name = extension.metaData.name ?: extension.id
        if (!extension.metaData.enabled) {
            toast("Ekstensi nonaktif. Nyalakan dengan saklar di kanan.")
            return
        }
        attachActionDelegate(extension)
        val action = actionStates[extension.id]?.effective()
        if (action == null) {
            val options = optionsUrlFor(extension)
            if (options != null) {
                openExtensionPage(extension, options)
            } else {
                toast(
                    "Popup $name belum siap. " +
                        "Muat ulang halaman akun lalu coba lagi.",
                )
            }
            return
        }
        if (pendingClickExtensionId == extension.id) return
        cancelPendingClick()
        pendingClickExtensionId = extension.id
        val watchdog = Runnable {
            if (destroyed || isFinishing || isDestroyed) return@Runnable
            if (pendingClickExtensionId != extension.id) return@Runnable
            pendingClickExtensionId = null
            pendingClickWatchdog = null
            if (popupSession != null &&
                popupExtensionId == extension.id
            ) {
                return@Runnable
            }
            val options = optionsUrlFor(extension)
            if (options != null) {
                toast(
                    "Popup $name tidak terbuka; membuka Options.",
                )
                openExtensionPage(extension, options)
            } else {
                toast(
                    "Popup $name tidak terbuka. Ekstensi mungkin " +
                        "tidak punya popup atau background-nya gagal; " +
                        "coba muat ulang halaman akun.",
                )
                showExtensionPanel()
            }
        }
        pendingClickWatchdog = watchdog
        uiHandler.postDelayed(watchdog, ACTION_CLICK_TIMEOUT_MS)
        closePopupPanel(keepPendingClick = true)
        // Action click is routed to the active tab session; make
        // sure ours is active.
        session?.let {
            runCatching {
                GeckoSpike.runtime(this).webExtensionController
                    .setTabActive(it, true)
            }
        }
        val clicked = runCatching { action.click() }.isSuccess
        if (!clicked) {
            cancelPendingClick()
            toast("Gagal mengklik aksi ekstensi $name.")
            showExtensionPanel()
        }
    }

    private fun cancelPendingClick() {
        pendingClickWatchdog?.let { uiHandler.removeCallbacks(it) }
        pendingClickWatchdog = null
        pendingClickExtensionId = null
    }

    // One shared delegate for every extension (the extension is a
    // parameter of each callback). The old code minted a new
    // delegate object on every attach, so repeated panel opens kept
    // replacing delegates and losing captured action state.
    private val actionDelegate = object : WebExtension.ActionDelegate {
        override fun onBrowserAction(
            extension: WebExtension,
            session: GeckoSession?,
            action: WebExtension.Action,
        ) {
            recordAction(extension, session, action, isPageAction = false)
        }

        override fun onPageAction(
            extension: WebExtension,
            session: GeckoSession?,
            action: WebExtension.Action,
        ) {
            recordAction(extension, session, action, isPageAction = true)
        }

        override fun onTogglePopup(
            extension: WebExtension,
            action: WebExtension.Action,
        ): GeckoResult<GeckoSession>? =
            openActionPopup(extension, toggle = true)

        override fun onOpenPopup(
            extension: WebExtension,
            action: WebExtension.Action,
        ): GeckoResult<GeckoSession>? =
            openActionPopup(extension, toggle = false)
    }

    private fun recordAction(
        extension: WebExtension,
        actionSession: GeckoSession?,
        action: WebExtension.Action,
        isPageAction: Boolean,
    ) {
        if (destroyed) return
        // session == null: new default. session === our account tab:
        // tab override. Any other session (popup/auth/other tab):
        // not ours to display or click — ignore instead of letting
        // it overwrite the registry entry.
        if (actionSession != null && actionSession !== session) return
        extensionsById[extension.id] = extension
        val state = actionStates.getOrPut(extension.id) { ActionState() }
        when {
            isPageAction && actionSession == null ->
                state.defaultPage = action
            isPageAction -> state.sessionPage = action
            actionSession == null -> state.defaultBrowser = action
            else -> state.sessionBrowser = action
        }
        val effective = state.effective()
        GeckoSpike.recordAction(
            extension.id, effective?.title, effective?.badgeText,
        )
    }

    // tabs.create / options page from inside an extension need a
    // TabDelegate, otherwise they silently do nothing.
    private val tabDelegate = object : WebExtension.TabDelegate {
        override fun onNewTab(
            extension: WebExtension,
            details: WebExtension.CreateTabDetails,
        ): GeckoResult<GeckoSession> {
            val child = GeckoSession(
                GeckoSessionSettings.Builder()
                    .contextId("account-$accountUuid")
                    .usePrivateMode(false)
                    .build(),
            )
            if (destroyed || isFinishing || isDestroyed) {
                return GeckoResult.fromValue(child)
            }
            wireSession(child)
            child.open(GeckoSpike.runtime(this@GeckoAccountActivity))
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed) {
                    runCatching { child.close() }
                    return@runOnUiThread
                }
                showAuthOverlay(
                    child,
                    title = extension.metaData.name ?: "Ekstensi",
                    isConnect = false,
                )
                details.url?.takeIf { it.isNotBlank() }
                    ?.let { child.loadUri(it) }
            }
            return GeckoResult.fromValue(child)
        }

        override fun onOpenOptionsPage(extension: WebExtension) {
            val options = optionsUrlFor(extension)
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                if (options != null) {
                    openExtensionPage(extension, options)
                } else {
                    toast(
                        "Ekstensi " +
                            (extension.metaData.name ?: extension.id) +
                            " tidak punya halaman Options.",
                    )
                }
            }
        }
    }

    private fun attachActionDelegate(extension: WebExtension) {
        if (destroyed) return
        val alreadyAttached = extension.id in delegateAttachedIds &&
            extensionsById[extension.id] === extension
        extensionsById[extension.id] = extension
        if (alreadyAttached) return
        delegateAttachedIds += extension.id
        runCatching { extension.setActionDelegate(actionDelegate) }
        // GeckoView routes browser/page actions per session: without
        // the session-level delegate the action never reaches us and
        // the popup never opens.
        session?.let {
            runCatching {
                it.webExtensionController
                    .setActionDelegate(extension, actionDelegate)
            }
        }
        runCatching { extension.setTabDelegate(tabDelegate) }
    }

    /** Options page / extension page in a large overlay panel. */
    private fun openExtensionPage(extension: WebExtension, url: String) {
        // Destroyed check BEFORE creating a session: the old popup
        // path created (and leaked) the session first.
        if (destroyed || isFinishing || isDestroyed) return
        cancelPendingClick()
        extensionsById[extension.id] = extension
        val popup = GeckoSession(
            GeckoSessionSettings.Builder()
                .contextId("account-$accountUuid")
                .usePrivateMode(false)
                .build(),
        )
        wireSession(popup)
        popup.open(GeckoSpike.runtime(this))
        showPopupSession(
            popup, url, extension.metaData.name ?: extension.id,
            extension.id, isOptions = true,
        )
    }

    private fun openActionPopup(
        extension: WebExtension,
        toggle: Boolean,
    ): GeckoResult<GeckoSession>? {
        // Destroyed check before creating any session; returning
        // null tells Gecko no popup will be displayed.
        if (destroyed || isFinishing || isDestroyed) return null
        cancelPendingClick()
        // Toggle: a second click on the same extension closes its
        // popup instead of stacking a fresh session over it.
        if (toggle && popupSession != null &&
            popupExtensionId == extension.id && !popupIsOptions
        ) {
            runOnUiThread { closePopupPanel() }
            return null
        }
        extensionsById[extension.id] = extension
        GeckoSpike.recordPopupOpened(this, extension.id, null)
        // Same per-account context as the account page, so the popup
        // sees this account's cookies/storage, not a shared jar.
        val popup = GeckoSession(
            GeckoSessionSettings.Builder()
                .contextId("account-$accountUuid")
                .usePrivateMode(false)
                .build(),
        )
        wireSession(popup)
        popup.open(GeckoSpike.runtime(this))
        val title = extension.metaData.name ?: extension.id
        runOnUiThread {
            showPopupSession(
                popup, null, title, extension.id, isOptions = false,
            )
        }
        return GeckoResult.fromValue(popup)
    }

    private fun showPopupSession(
        popup: GeckoSession,
        uri: String?,
        title: String = "Ekstensi",
        extensionId: String? = null,
        isOptions: Boolean = false,
    ) {
        if (destroyed || isFinishing || isDestroyed) {
            runCatching { popup.close() }
            return
        }
        // Replace, never stack: close the previous popup session
        // before showing the new one (the old code overwrote
        // popupSession and leaked the old session + its delegates).
        val previous = popupSession
        cancelPopupWatchdog()
        popupGeneration++
        if (previous != null && previous !== popup) {
            panelRoot.post { runCatching { previous.close() } }
        }
        popupSession = popup
        popupExtensionId = extensionId
        popupIsOptions = isOptions
        popupLoaded = false
        val view = GeckoView(this)
        popupView = view
        view.setSession(popup)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(listBg, borderColor, 12)
            elevation = dp(8).toFloat()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
        }
        header.addView(sourceText(
            if (isOptions) "$title \u00B7 Options" else title,
            14f, textMain, medium = true,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            gravity = Gravity.CENTER_VERTICAL
        })
        val extension = extensionId?.let { extensionsById[it] }
        val optionsUrl = extension?.let { optionsUrlFor(it) }
        if (!isOptions && extension != null && optionsUrl != null) {
            header.addView(sourceButton("Options").apply {
                layoutParams = LinearLayout.LayoutParams(-2, dp(44))
                contentDescription = "Buka Options $title"
                setOnClickListener {
                    openExtensionPage(extension, optionsUrl)
                }
            })
        }
        header.addView(sourceButton("\u21BB").apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            contentDescription = "Muat ulang popup"
            setOnClickListener { reloadPopup() }
        })
        header.addView(sourceButton("\u2715").apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            contentDescription = "Tutup popup ekstensi"
            setOnClickListener { closePopupPanel() }
        })
        panel.addView(header)
        val progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(-1, dp(3))
            visibility = View.VISIBLE
        }
        popupProgress = progress
        panel.addView(progress)
        // Error bar (watchdog / load failure): message + Muat ulang
        // + Options, replacing the endless spinner.
        val errorText = sourceText("", 13f, textMain)
        popupErrorText = errorText
        val errorBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        errorBar.addView(errorText)
        val errorButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        errorButtons.addView(sourceButton("Muat ulang").apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                topMargin = dp(6)
            }
            setOnClickListener { reloadPopup() }
        })
        if (!isOptions && extension != null && optionsUrl != null) {
            errorButtons.addView(sourceButton("Options").apply {
                layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                    topMargin = dp(6)
                    marginStart = dp(8)
                }
                setOnClickListener {
                    openExtensionPage(extension, optionsUrl)
                }
            })
        }
        errorBar.addView(errorButtons)
        popupErrorBar = errorBar
        panel.addView(errorBar)
        val screenHeight = resources.displayMetrics.heightPixels
        val screenWidth = resources.displayMetrics.widthPixels
        if (isOptions) {
            // Options pages are full forms: large overlay, not the
            // small popup panel they used to be squeezed into.
            val height = (screenHeight * 0.85f).toInt()
                .coerceAtLeast(dp(320))
            panel.addView(
                view,
                LinearLayout.LayoutParams(-1, height),
            )
            showPanel(
                panel,
                widthPx = minOf(dp(560), screenWidth - dp(24))
                    .coerceAtLeast(dp(280)),
            )
        } else {
            val maxPopupHeight = (screenHeight * 0.7f).toInt()
                .coerceAtLeast(dp(200))
            panel.addView(
                view,
                LinearLayout.LayoutParams(-1, minOf(dp(480), maxPopupHeight)),
            )
            showPanel(panel)
        }
        armPopupWatchdog()
        if (uri != null) popup.loadUri(uri)
    }

    private fun reloadPopup() {
        if (destroyed || isFinishing || isDestroyed) return
        val popup = popupSession ?: return
        popupLoaded = false
        hidePopupError()
        popupProgress?.visibility = View.VISIBLE
        armPopupWatchdog()
        runCatching { popup.reload() }
    }

    private fun showPopupError(message: String) {
        popupErrorText?.text = message
        popupErrorBar?.visibility = View.VISIBLE
    }

    private fun hidePopupError() {
        popupErrorBar?.visibility = View.GONE
    }

    private fun cancelPopupWatchdog() {
        popupWatchdog?.let { uiHandler.removeCallbacks(it) }
        popupWatchdog = null
    }

    /**
     * ~10s watchdog: a popup that has not finished loading (waiting
     * on a permission nobody answered, dead background, hung page)
     * stops spinning and offers Muat ulang / Options.
     */
    private fun armPopupWatchdog() {
        cancelPopupWatchdog()
        val generation = popupGeneration
        val watchdog = Runnable {
            if (destroyed || isFinishing || isDestroyed) return@Runnable
            if (generation != popupGeneration) return@Runnable
            if (popupSession == null || popupLoaded) return@Runnable
            popupProgress?.visibility = View.GONE
            showPopupError(
                (if (popupIsOptions) "Options" else "Popup") +
                    " belum selesai dimuat setelah " +
                    "${POPUP_WATCHDOG_MS / 1000} detik. Ekstensi " +
                    "mungkin menunggu izin atau background-nya " +
                    "tidak merespons. Coba Muat ulang" +
                    if (popupOptionsAvailable()) {
                        ", atau buka Options."
                    } else {
                        "."
                    },
            )
        }
        popupWatchdog = watchdog
        uiHandler.postDelayed(watchdog, POPUP_WATCHDOG_MS)
    }

    private fun showPanel(panel: View, widthPx: Int? = null) {
        panelRoot.removeAllViews()
        panelRoot.visibility = View.VISIBLE
        panelRoot.setOnClickListener { closePopupPanel() }
        val width = widthPx
            ?: minOf(dp(360), resources.displayMetrics.widthPixels - dp(24))
        val params = FrameLayout.LayoutParams(width, -2).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(8)
            marginEnd = dp(12)
        }
        panel.setOnClickListener { }
        panelRoot.addView(panel, params)
    }

    private fun closePopupPanel(keepPendingClick: Boolean = false) {
        // Extension list/popup only. Never touches the auth session, so
        // dismissing the panel cannot kill a Connect flow.
        cancelPopupWatchdog()
        if (!keepPendingClick) cancelPendingClick()
        popupGeneration++
        panelGeneration++
        panelRoot.removeAllViews()
        panelRoot.visibility = View.GONE
        val closing = popupSession
        popupSession = null
        popupView = null
        popupExtensionId = null
        popupIsOptions = false
        popupLoaded = false
        popupProgress = null
        popupErrorBar = null
        popupErrorText = null
        if (closing != null) {
            panelRoot.post { runCatching { closing.close() } }
        }
    }

    // ---- Install flows ----

    private fun promptInstall(
        extension: WebExtension,
        permissions: Array<String>,
        origins: Array<String>,
        dataCollection: Array<String>,
    ): GeckoResult<WebExtension.PermissionPromptResponse> {
        // GeckoView 162: install prompts answer with a
        // PermissionPromptResponse (permissions / private mode /
        // technical-and-interaction data), not AllowOrDeny.
        val result = GeckoResult<WebExtension.PermissionPromptResponse>()
        promptExtension(extension, permissions, origins, dataCollection,
            onAllow = {
                result.complete(
                    WebExtension.PermissionPromptResponse(true, false, true),
                )
            },
            onDeny = {
                result.complete(
                    WebExtension.PermissionPromptResponse(false, false, false),
                )
            },
        )
        return result
    }

    private fun promptOptional(
        extension: WebExtension,
        permissions: Array<String>,
        origins: Array<String>,
        dataCollection: Array<String>,
    ): GeckoResult<AllowOrDeny> {
        val result = GeckoResult<AllowOrDeny>()
        promptExtension(extension, permissions, origins, dataCollection,
            onAllow = { result.complete(AllowOrDeny.ALLOW) },
            onDeny = { result.complete(AllowOrDeny.DENY) },
        )
        return result
    }

    private fun promptExtension(
        extension: WebExtension,
        permissions: Array<String>,
        origins: Array<String>,
        dataCollection: Array<String>,
        onAllow: () -> Unit,
        onDeny: () -> Unit,
    ) {
        runOnUiThread {
            if (destroyed || isFinishing || isDestroyed) {
                onDeny()
                return@runOnUiThread
            }
            val name = extension.metaData.name ?: extension.id
            val detail: String = (permissions.asList() + origins.asList() + dataCollection.asList())
                .joinToString("\n").ifBlank { "-" }
            val shown = runCatching {
            AlertDialog.Builder(this)
                .setTitle("Pasang ekstensi?")
                .setMessage("$name\n\nIzin yang diminta:\n$detail")
                .setPositiveButton("Pasang") { _, _ -> onAllow() }
                .setNegativeButton("Batal") { _, _ -> onDeny() }
                .setOnCancelListener { onDeny() }
                .show()
            }.isSuccess
            if (!shown) onDeny()
        }
    }

    private fun promptInstallFromUrl() {
        val input = EditText(this).apply {
            hint = "URL AMO / Chrome Web Store / .xpi / .zip / .crx"
            setTextColor(textMain)
            setHintTextColor(textSub)
        }
        AlertDialog.Builder(this)
            .setTitle("Pasang ekstensi dari URL")
            .setView(input)
            .setPositiveButton("Pasang") { _, _ ->
                val url = input.text.toString().trim()
                val isChromeId =
                    GeckoSpike.chromeWebStoreIdFromUrl(url) != null
                if (!url.startsWith("https://") && !isChromeId) {
                    toast("URL harus https.")
                    return@setPositiveButton
                }
                val needsUnsignedConsent = isChromeId ||
                    url.substringBefore('?').endsWith(".zip", ignoreCase = true) ||
                    url.substringBefore('?').endsWith(".crx", ignoreCase = true)
                if (needsUnsignedConsent) {
                    confirmUnsignedInstallUrl(url)
                    return@setPositiveButton
                }
                installExtensionUrl(url)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun confirmUnsignedInstallUrl(url: String) {
        AlertDialog.Builder(this)
            .setTitle("Ekstensi Chrome belum ditandatangani Mozilla")
            .setMessage(
                "Paket Chrome ini akan dikonversi menjadi XPI unsigned " +
                    "dan dipasang dengan mematikan sementara pemeriksaan " +
                    "tanda tangan. Hanya lanjutkan bila kamu percaya sumbernya.",
            )
            .setPositiveButton("Saya paham, pasang") { _, _ ->
                installExtensionUrl(url)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun installExtensionUrl(url: String) {
        closePopupPanel()
        toast("Memasang ekstensi\u2026")
        GeckoSpike.installFromUrl(this, url) { result ->
            runOnUiThread {
                if (destroyed || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                result.fold(
                    onSuccess = { ext ->
                        toast("Terpasang: ${ext.metaData.name ?: ext.id}")
                        refreshExtensionDelegates()
                        showExtensionPanel()
                    },
                    onFailure = { error ->
                        toast("Gagal pasang: ${GeckoSpike.describeError(error)}")
                    },
                )
            }
        }
    }

    private fun pickExtensionFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_PICK_EXTENSION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FILE_UPLOAD -> {
                val prompt = filePrompt
                val result = fileResult
                filePrompt = null; fileResult = null
                if (prompt == null || result == null) return
                if (resultCode != RESULT_OK || data?.data == null) {
                    result.complete(prompt.dismiss())
                    return
                }
                val uris = mutableListOf<Uri>()
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
                }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                result.complete(prompt.confirm(this, uris.toTypedArray()))
            }
            REQ_PICK_EXTENSION -> {
                if (resultCode != RESULT_OK) return
                val uri = data?.data ?: return
                // Real display name (content:// lastPathSegment is an
                // opaque document id, which broke .xpi detection).
                val name = queryDisplayName(uri)
                    ?: uri.lastPathSegment
                    ?: "extension"
                val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val local = File(
                    cacheDir,
                    "gecko-pick-${System.currentTimeMillis()}-$safeName",
                )
                try {
                    val maxBytes = 50L * 1024 * 1024
                    contentResolver.openInputStream(uri)?.use { input ->
                        local.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > maxBytes) {
                                    throw IllegalStateException(
                                        "File ekstensi terlalu besar (maks 50 MB)",
                                    )
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    } ?: throw IllegalStateException("Tidak bisa membaca file")
                } catch (t: Throwable) {
                    local.delete()
                    toast("Gagal membaca file: ${t.message}")
                    return
                }
                if (name.endsWith(".xpi", ignoreCase = true)) {
                    // installFromFile records manifest popup/options
                    // paths and posts the install to the main thread.
                    GeckoSpike.installFromFile(this, local) { result ->
                        local.delete()
                        runOnUiThread {
                            if (destroyed || isFinishing || isDestroyed) {
                                return@runOnUiThread
                            }
                            result.fold(
                                onSuccess = { ext ->
                                    toast("Terpasang: ${ext.metaData.name ?: ext.id}")
                                    refreshExtensionDelegates()
                                    showExtensionPanel()
                                },
                                onFailure = { error ->
                                    toast("Gagal pasang XPI: ${GeckoSpike.describeError(error)}")
                                },
                            )
                        }
                    }
                } else {
                    confirmUnsignedInstall(local)
                }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun confirmUnsignedInstall(local: File) {
        AlertDialog.Builder(this)
            .setTitle("Ekstensi Chrome belum ditandatangani Mozilla")
            .setMessage(
                "File ini akan dikonversi menjadi XPI unsigned dan dipasang " +
                    "dengan mematikan sementara pemeriksaan tanda tangan. " +
                    "Hanya lanjutkan bila kamu percaya sumbernya. " +
                    "Bila GeckoView versi ini menolak unsigned, kegagalannya akan ditampilkan apa adanya.",
            )
            .setPositiveButton("Saya paham, pasang") { _, _ ->
                GeckoSpike.installChromeConverted(this, local) { result ->
                    local.delete()
                    runOnUiThread {
                        if (destroyed || isFinishing || isDestroyed) {
                            return@runOnUiThread
                        }
                        result.fold(
                            onSuccess = { ext ->
                                toast("Terpasang: ${ext.metaData.name ?: ext.id}")
                                refreshExtensionDelegates()
                                showExtensionPanel()
                            },
                            onFailure = { error ->
                                toast("Gagal pasang unsigned: ${GeckoSpike.describeError(error)}")
                            },
                        )
                    }
                }
            }
            .setNegativeButton("Batal") { _, _ -> local.delete() }
            .setOnCancelListener { local.delete() }
            .show()
    }

    // ---- Connector connect flow -------------------------------------
    // Detected Connect (bridge click, SPA, popup, redirect) -> choice:
    // phone browser (Custom Tab, saved Google/X accounts), native app
    // when it claims the OAuth URL, or in-app (same account profile).
    // Return is detected via onResume/deep link; Connected is shown
    // only after the bridge probe reads it from this account's session.

    private fun pathTemplate(path: String): String =
        path.split('/').joinToString("/") { seg ->
            if (seg.length > 24 || seg.any { it.isDigit() }) ":id" else seg
        }

    private fun diag(line: String) {
        diagLines.add(line.take(200))
        while (diagLines.size > 60) diagLines.removeAt(0)
        AccountSessionCoordinator.saveConnectorDiagnostics(
            applicationContext, accountUuid, diagLines.joinToString("\n"),
        )
    }

    private fun onBridgeMessage(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        runOnUiThread {
            if (destroyed || isFinishing || isDestroyed) return@runOnUiThread
            when (obj.optString("type")) {
                "connect-click", "connect-spa" -> {
                    val slug = obj.optString("slug").lowercase()
                        .filter { it.isLetterOrDigit() || it == '-' }
                    val url = obj.optString("url")
                    connectIntentAtMs = System.currentTimeMillis()
                    if (slug.isNotEmpty()) {
                        connectSlug = slug
                        connectLabel =
                            AccountSessionCoordinator.connectorLabelFor(slug)
                    }
                    diag("detect-" + obj.optString("type") +
                        " slug=" + slug.ifEmpty { "?" })
                    // Watchdog: click seen but no navigation follows
                    // (SPA swallowed it) -> offer the known connect URL.
                    val intentAt = connectIntentAtMs
                    uiHandler.postDelayed({
                        if (destroyed || isFinishing || isDestroyed ||
                            connectIntentAtMs != intentAt ||
                            connectDialogShowing || pendingConnect ||
                            externalPending != null
                        ) return@postDelayed
                        val target = url.takeIf {
                            AccountSessionCoordinator.isConnectorConnectUrl(
                                runCatching { Uri.parse(it) }.getOrNull(),
                            )
                        } ?: slug.takeIf { it.isNotEmpty() }?.let {
                            "https://agent.meta.ai/connectors/connect/$it"
                        } ?: return@postDelayed
                        diag("watchdog slug=$slug no-navigation")
                        showConnectChoice(Uri.parse(target), session)
                    }, 6_000L)
                }
                "probe-result" -> {
                    val id = obj.optInt("requestId", -1)
                    val callback = probeCallbacks.remove(id) ?: return@runOnUiThread
                    var state = obj.optString("state", "unknown")
                    val source = obj.optString("source", "none")
                    if (state != "connected" && state != "not_connected") {
                        state = "unknown"
                    }
                    diag("probe slug=$connectSlug state=$state source=$source" +
                        " evidence=" + obj.optString("evidence").take(60)
                            .replace(Regex("[^A-Za-z0-9 _./:-]"), ""))
                    callback(state, source)
                }
            }
        }
    }

    private fun nativeAppAvailable(uri: Uri): String? {
        val app = AccountSessionCoordinator.nativeAuthAppFor(uri) ?: return null
        val pm = packageManager
        for (pkg in app.packages) {
            val installed = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
            if (!installed) continue
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                `package` = pkg
            }
            val resolves = runCatching {
                pm.resolveActivity(intent, 0)?.activityInfo?.packageName == pkg
            }.getOrDefault(false)
            if (resolves) return app.label
        }
        return null
    }

    private fun showConnectChoice(rawUri: Uri, originSession: GeckoSession?) {
        if (destroyed || isFinishing || isDestroyed) return
        if (connectDialogShowing) return
        // A blank/invalid connect URL must never reach the phone
        // browser (blank unclickable Custom Tab). Rebuild the known
        // connect URL from the detected slug instead.
        val uri = if ((rawUri.scheme == "https" || rawUri.scheme == "http") &&
            !rawUri.host.isNullOrBlank()
        ) {
            rawUri
        } else if (connectSlug.isNotEmpty()) {
            diag("connect-url-rebuilt slug=$connectSlug")
            Uri.parse("https://agent.meta.ai/connectors/connect/$connectSlug")
        } else {
            diag("connect-url-invalid scheme=" + (rawUri.scheme ?: ""))
            toast("Link connect tidak valid. Ketuk Connect sekali lagi.")
            return
        }
        // Hide the (usually blank) auth overlay behind the dialog so
        // the page stays visible and clickable; in-app choice restores it.
        authRoot?.visibility = View.GONE
        val slug = AccountSessionCoordinator.connectorSlugFor(uri)
            .ifEmpty { connectSlug }
        if (slug.isNotEmpty()) {
            connectSlug = slug
            connectLabel = AccountSessionCoordinator.connectorLabelFor(slug)
        }
        val label = connectLabel.ifEmpty { "Konektor" }
        returnUrl = currentUrl.takeIf {
            it.startsWith("https://") &&
                !AccountSessionCoordinator.isConnectorConnectUrl(
                    runCatching { Uri.parse(it) }.getOrNull(),
                )
        } ?: returnUrl
        val alias = intent.getStringExtra(EXTRA_ALIAS).orEmpty()
        val identity = if (alias.contains("@")) {
            "Akun tujuan di Multi Muse: $alias"
        } else {
            "Cek email akun ini di menu akun/profil halaman Muse " +
                "sebelum lanjut."
        }
        val isGoogle = slug.startsWith("google") || slug == "gmail" ||
            (uri.host ?: "").contains("google")
        val nativeLabel = nativeAppAvailable(uri)
        diag("dialog slug=$slug host=" + (uri.host ?: "") +
            " path=" + pathTemplate(uri.path.orEmpty()) +
            " native=" + (nativeLabel ?: "none"))
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        container.addView(sourceText(
            "Connector terhubung ke akun Muse yang login di browser HP / " +
                "aplikasi yang membuka halaman connect — bukan otomatis " +
                "ke akun ini.\n\n$identity\n\n" +
                "Browser HP" + (if (isGoogle) " (wajib untuk Google)" else "") +
                ": akun Google/X yang sudah login di sana terpakai; " +
                "pastikan login Muse dengan email yang sama.\n\n" +
                "Di aplikasi ini: binding pasti ke akun ini" +
                (if (isGoogle) ", tapi Google bisa menolak login tertanam" else "") +
                ".",
            14f, textMain,
        ))
        var dialogRef: AlertDialog? = null
        fun choice(text: String, action: () -> Unit) {
            container.addView(sourceButton(text).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply {
                    topMargin = dp(8)
                }
                setOnClickListener {
                    dialogRef?.dismiss()
                    connectDialogShowing = false
                    action()
                }
            })
        }
        if (nativeLabel != null) {
            choice("Aplikasi $nativeLabel di HP ini") {
                diag("choice=native slug=$slug")
                if (!launchExternal(uri, slug, nativeFirst = true)) {
                    showBanner(
                        "Aplikasi $nativeLabel tidak bisa membuka connect. " +
                            "Coba Browser HP atau Di aplikasi ini.",
                        isError = true, showCheck = false, showRetry = true,
                    )
                }
            }
        }
        choice("Browser HP (disarankan)") {
            diag("choice=browser slug=$slug")
            if (!launchExternal(uri, slug, nativeFirst = false)) {
                showBanner(
                    "Tidak ada browser HP yang bisa membuka connect. " +
                        "Coba Di aplikasi ini atau Salin link.",
                    isError = true, showCheck = false, showRetry = true,
                )
            }
        }
        choice("Di aplikasi ini") {
            diag("choice=in-app slug=$slug")
            inAppConnectUri = uri.toString()
            pendingConnect = true
            val target = originSession ?: session
            if (target != null && target !== session) {
                if (target === authSession && authRoot != null) {
                    authRoot?.visibility = View.VISIBLE
                } else {
                    showAuthOverlay(target)
                }
                target.loadUri(uri.toString())
            } else {
                connectInMainSession = true
                session?.loadUri(uri.toString())
            }
            showBanner(
                "Connect $label di aplikasi ini. Setelah selesai, " +
                    "status diperiksa otomatis dari server.",
                isError = false, showCheck = true, showRetry = false,
            )
        }
        choice("Salin link connect") {
            diag("choice=copy slug=$slug")
            val clipboard = getSystemService(CLIPBOARD_SERVICE)
                as? android.content.ClipboardManager
            clipboard?.setPrimaryClip(
                android.content.ClipData.newPlainText(
                    "connect-link", uri.toString(),
                ),
            )
            toast("Link connect $label disalin. Buka di browser HP yang " +
                "login Muse dengan email yang sama.")
        }
        choice("Detail diagnostik") { showDiagnostics() }
        choice("Batal") {
            diag("choice=cancel slug=$slug")
            closeAuthOverlay(closeSession = true)
            pendingConnect = false
            showBanner(
                "Connect $label dibatalkan — belum ada yang terhubung.",
                isError = false, showCheck = false, showRetry = false,
            )
        }
        val dialog = runCatching {
            AlertDialog.Builder(this)
                .setTitle("Hubungkan $label?")
                .setView(ScrollView(this).apply { addView(container) })
                .setOnCancelListener {
                    connectDialogShowing = false
                    closeAuthOverlay(closeSession = true)
                    pendingConnect = false
                    diag("choice=cancel-back slug=$slug")
                }
                .create()
        }.getOrNull() ?: return
        dialogRef = dialog
        connectDialogShowing = true
        runCatching { dialog.show() }.onFailure {
            connectDialogShowing = false
            diag("dialog-failed slug=$slug error=" + it.javaClass.simpleName)
        }
    }

    /** Phone browser / native app launch; pending armed before launch. */
    private fun launchExternal(rawUri: Uri, slug: String, nativeFirst: Boolean): Boolean {
        val uri = if ((rawUri.scheme == "https" || rawUri.scheme == "http") &&
            !rawUri.host.isNullOrBlank()
        ) {
            rawUri
        } else if (slug.isNotEmpty()) {
            Uri.parse("https://agent.meta.ai/connectors/connect/$slug")
        } else {
            diag("launch-rejected scheme=" + (rawUri.scheme ?: ""))
            return false
        }
        cancelVerification()
        closeAuthOverlay(closeSession = true)
        pendingConnect = false
        val label = AccountSessionCoordinator.connectorLabelFor(slug)
        val pending = AccountSessionCoordinator.PendingExternalAuth(
            uuid = accountUuid,
            returnUrl = returnUrl,
            authHost = uri.host.orEmpty(),
            launchedAtMs = System.currentTimeMillis(),
            connectorSlug = slug,
            connectorLabel = label,
        )
        externalPending = pending
        externalLeftApp = false
        AccountSessionCoordinator.savePendingExternalAuth(
            applicationContext, pending,
        )
        diag("launch slug=$slug host=" + (uri.host ?: "") +
            " path=" + pathTemplate(uri.path.orEmpty()) +
            " nativeFirst=$nativeFirst")
        if (nativeFirst) {
            val native = AccountSessionCoordinator.tryOpenNativeAuthApp(this, uri)
            diag("native-app " + native.detail)
            if (native.label != null) {
                showBanner(
                    "Dibuka di aplikasi ${native.label} — selesaikan " +
                        "otorisasi di sana, lalu kembali; status " +
                        "diperiksa otomatis.",
                    isError = false, showCheck = true, showRetry = false,
                )
                return true
            }
        }
        var launched = false
        var detail = ""
        val customTabPkg = runCatching {
            CustomTabsClient.getPackageName(this, null)
        }.getOrNull()
        if (!customTabPkg.isNullOrBlank()) {
            try {
                val tab = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                    .setInstantAppsEnabled(false)
                    .build()
                // No package pin (see openExternalLink).
                tab.launchUrl(this, uri)
                launched = true
                detail = "custom-tab:$customTabPkg"
            } catch (t: Throwable) {
                detail = "custom-tab-failed:" + t.javaClass.simpleName
            }
        }
        if (!launched) {
            launched = try {
                val view = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
                if (!customTabPkg.isNullOrBlank()) {
                    startActivity(view)
                    detail = "browser-default"
                } else {
                    val browsers = packageManager.queryIntentActivities(view, 0)
                    if (browsers.isEmpty()) {
                        throw android.content.ActivityNotFoundException("no browser")
                    }
                    startActivity(Intent.createChooser(view, "Buka connect di browser"))
                    detail = "browser-chooser:" + browsers.size
                }
                true
            } catch (t: Throwable) {
                detail += " fallback-failed:" + t.javaClass.simpleName
                false
            }
        }
        diag("launch-result launched=$launched $detail")
        if (!launched) {
            externalPending = null
            AccountSessionCoordinator.clearPendingExternalAuth(
                applicationContext, accountUuid,
            )
            return false
        }
        showBanner(
            "Dibuka di browser HP — pastikan login Muse dengan email " +
                "yang sama, selesaikan connect, lalu kembali ke aplikasi.",
            isError = false, showCheck = true, showRetry = false,
        )
        return true
    }

    private fun checkExternalReturn() {
        val pending = externalPending ?: AccountSessionCoordinator
            .loadPendingExternalAuth(applicationContext, accountUuid)
            ?.also { externalPending = it } ?: return
        externalLeftApp = false
        connectSlug = pending.connectorSlug
        connectLabel = pending.connectorLabel.ifEmpty {
            AccountSessionCoordinator.connectorLabelFor(connectSlug)
        }
        returnUrl = pending.returnUrl.ifBlank { returnUrl }
        diag("return-check slug=" + connectSlug.ifEmpty { "?" } +
            " ageMs=" + (System.currentTimeMillis() - pending.launchedAtMs))
        showBanner(
            "Kembali — memeriksa status $connectLabel di akun ini…",
            isError = false, showCheck = false, showRetry = false,
        )
        if (connectSlug.isEmpty()) {
            session?.reload()
            externalPending = null
            AccountSessionCoordinator.clearPendingExternalAuth(
                applicationContext, accountUuid,
            )
            return
        }
        scheduleVerification()
    }

    private fun cancelVerification() {
        verifySeq += 1
        verifyRunnables.forEach { uiHandler.removeCallbacks(it) }
        verifyRunnables.clear()
    }

    private fun scheduleVerification() {
        cancelVerification()
        val seq = verifySeq
        val delays = longArrayOf(0L, 3_000L, 8_000L, 15_000L, 30_000L, 60_000L)
        for ((index, delay) in delays.withIndex()) {
            val runnable = Runnable {
                if (seq != verifySeq || destroyed || isFinishing || isDestroyed) {
                    return@Runnable
                }
                probeStatus { state, source ->
                    if (seq != verifySeq || destroyed ||
                        isFinishing || isDestroyed
                    ) return@probeStatus
                    when {
                        state == "connected" -> {
                            cancelVerification()
                            onConfirmedConnected(source)
                        }
                        index < delays.lastIndex -> {
                            // Fresh server state for the next probe,
                            // without yanking the user out of chat.
                            val path = runCatching {
                                Uri.parse(currentUrl).path
                            }.getOrNull().orEmpty()
                            if (path.contains("connector") ||
                                path.contains("vault") ||
                                currentUrl == returnUrl
                            ) session?.reload()
                        }
                        else -> onVerifyNotConnected(state)
                    }
                }
            }
            verifyRunnables.add(runnable)
            uiHandler.postDelayed(runnable, delay)
        }
    }

    private fun probeStatus(callback: (String, String) -> Unit) {
        val id = ++probeRequestId
        probeCallbacks[id] = callback
        val terms = AccountSessionCoordinator
            .connectorSearchTerms(connectSlug, connectLabel)
        val request = JSONObject()
            .put("type", "probe")
            .put("requestId", id)
            .put("slug", connectSlug)
            .put("label", connectLabel)
            .put("terms", JSONArray(terms))
            .toString()
        if (!GeckoSpike.sendBridgeMessage(request)) {
            probeCallbacks.remove(id)
            diag("probe slug=$connectSlug bridge-unavailable")
            callback("unknown", "none")
            return
        }
        uiHandler.postDelayed({
            probeCallbacks.remove(id)?.invoke("unknown", "none")
        }, 6_000L)
    }

    private fun onConfirmedConnected(source: String) {
        diag("connected slug=$connectSlug source=$source")
        externalPending = null
        externalLeftApp = false
        AccountSessionCoordinator.clearPendingExternalAuth(
            applicationContext, accountUuid,
        )
        val proof = if (source == "api") "terkonfirmasi server"
            else "terkonfirmasi di halaman akun ini"
        showBanner(
            "✓ $connectLabel terhubung ke akun ini ($proof) dan siap dipakai.",
            isError = false, showCheck = false, showRetry = false,
        )
        session?.reload()
    }

    private fun onVerifyNotConnected(state: String) {
        diag("verify-finished slug=$connectSlug state=$state")
        val alias = intent.getStringExtra(EXTRA_ALIAS).orEmpty()
        val sameEmail = if (alias.contains("@")) alias else "email akun ini"
        val text = if (state == "not_connected") {
            "✕ $connectLabel belum terhubung ke akun ini. Penyebab " +
                "paling mungkin: browser HP login Muse dengan akun lain. " +
                "Di browser HP login Muse dengan $sameEmail, lalu ulangi " +
                "Connect $connectLabel."
        } else {
            "? Status $connectLabel belum bisa dipastikan — belum " +
                "terkonfirmasi terhubung. Buka halaman Connectors akun " +
                "ini atau cek lagi."
        }
        showBanner(text, isError = true, showCheck = true, showRetry = true)
    }

    private fun showBanner(
        text: String,
        isError: Boolean,
        showCheck: Boolean,
        showRetry: Boolean,
    ) {
        if (destroyed || isFinishing || isDestroyed) return
        runOnUiThread {
            if (destroyed || isFinishing || isDestroyed) return@runOnUiThread
            bannerRoot?.let { contentRoot.removeView(it) }
            val banner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(listBg, if (isError) primary else borderColor, 12)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                elevation = dp(8).toFloat()
            }
            banner.addView(sourceText(text, 13f, textMain))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            if (showCheck) {
                row.addView(sourceButton("Cek status").apply {
                    layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                        topMargin = dp(8)
                    }
                    setOnClickListener {
                        diag("manual-check slug=$connectSlug")
                        showBanner(
                            "Memeriksa status $connectLabel di akun ini…",
                            isError = false, showCheck = false, showRetry = false,
                        )
                        scheduleVerification()
                    }
                })
            }
            if (showRetry) {
                row.addView(sourceButton("Ulangi Connect").apply {
                    layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                        topMargin = dp(8)
                        marginStart = dp(8)
                    }
                    setOnClickListener {
                        val slug = connectSlug
                        if (slug.isNotEmpty()) {
                            showConnectChoice(
                                Uri.parse(
                                    "https://agent.meta.ai/connectors/connect/$slug",
                                ),
                                session,
                            )
                        }
                    }
                })
            }
            row.addView(sourceButton("Tutup").apply {
                layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                    topMargin = dp(8)
                    marginStart = dp(8)
                }
                setOnClickListener {
                    bannerRoot?.let { contentRoot.removeView(it) }
                    bannerRoot = null
                }
            })
            banner.addView(row)
            bannerRoot = banner
            contentRoot.addView(
                banner,
                FrameLayout.LayoutParams(-1, -2).apply {
                    gravity = Gravity.BOTTOM
                    setMargins(dp(12), 0, dp(12), dp(12))
                },
            )
        }
    }

    private fun showDiagnostics() {
        val text = AccountSessionCoordinator
            .loadConnectorDiagnostics(applicationContext, accountUuid)
            .ifBlank { "Belum ada diagnostik untuk akun ini." }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("Detail diagnostik konektor")
                .setMessage(text)
                .setPositiveButton("Salin") { _, _ ->
                    val clipboard = getSystemService(CLIPBOARD_SERVICE)
                        as? android.content.ClipboardManager
                    clipboard?.setPrimaryClip(
                        android.content.ClipData.newPlainText(
                            "connector-diagnostics", text,
                        ),
                    )
                }
                .setNegativeButton("Tutup", null)
                .show()
        }
    }

    private fun toast(message: String) {
        if (destroyed) return
        runOnUiThread {
            if (!destroyed && !isDestroyed) {
                runCatching {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            authRoot != null && authCanGoBack -> authSession?.goBack()
            authRoot != null && authOverlayIsConnect -> finishConnectReturn()
            authRoot != null -> closeAuthOverlay(closeSession = true)
            panelRoot.visibility == View.VISIBLE -> closePopupPanel()
            canGoBack -> session?.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        destroyed = true
        cancelPopupWatchdog()
        cancelPendingClick()
        popupGeneration++
        panelGeneration++
        androidPermissionCallback?.let { runCatching { it.reject() } }
        androidPermissionCallback = null
        androidPermissionNames = emptyArray()
        // Detach extension delegates so a dead activity is not
        // kept alive (or called) through the runtime's extensions.
        extensionsById.values.forEach { extension ->
            runCatching { extension.setActionDelegate(null) }
            runCatching { extension.setTabDelegate(null) }
            session?.let { tab ->
                runCatching {
                    tab.webExtensionController
                        .setActionDelegate(extension, null)
                }
            }
        }
        extensionsById.clear()
        actionStates.clear()
        delegateAttachedIds.clear()
        popupExtensionId = null
        popupProgress = null
        popupErrorBar = null
        popupErrorText = null
        GeckoSpike.clearAccountProxy()
        cancelVerification()
        probeCallbacks.clear()
        if (GeckoSpike.bridgeMessageHandler != null) {
            GeckoSpike.bridgeMessageHandler = null
        }
        // Only clear prompt callbacks if they still point at this
        // activity; another foreground activity may have registered.
        if (GeckoSpike.promptActivity?.get() === this) {
            GeckoSpike.permissionPrompt = null
            GeckoSpike.optionalPrompt = null
        }
        GeckoSpike.unregisterAccountActivity(this)
        runCatching { authSession?.close() }
        authSession = null
        runCatching { popupSession?.close() }
        popupSession = null
        session?.let {
            runCatching {
                GeckoSpike.runtimeIfCreated()?.webExtensionController
                    ?.setTabActive(it, false)
            }
            runCatching { it.close() }
        }
        session = null
        super.onDestroy()
    }
}
