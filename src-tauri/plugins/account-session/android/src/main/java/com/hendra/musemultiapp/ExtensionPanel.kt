package com.hendra.musemultiapp

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Puzzle panel for the Android account toolbar: lists installed browser
 * extensions (data built by Rust `chrome_extensions::build_extension_panel_json`
 * from the same `meta.json` storage as the manager UI), toggles them, and
 * opens each extension's popup (`action.default_popup` /
 * `browser_action.default_popup`) or options page in an in-app dialog
 * WebView that serves the installed files from `extensionsRoot`.
 *
 * Popup/options pages get a `chrome.*` shim (storage/runtime/tabs/
 * scripting subset). `chrome.tabs.sendMessage`, `chrome.runtime.sendMessage`
 * and `chrome.scripting.executeScript` are bridged through the native side
 * into the account page's content-script runtime
 * (`__maamBrowserExtensions.dispatchPopupMessage` / `evalPopupCode`), so a
 * popup can really talk to its content script in the open account tab.
 *
 * Honest subset limits: no background service worker/page (messages go to
 * content-script listeners, not a background), popup storage lives in the
 * popup WebView origin (not shared with the content script's per-account
 * localStorage), and APIs beyond the shim stubs do not exist.
 */
data class PanelExtension(
    val id: String,
    val chromeId: String?,
    val name: String,
    val version: String,
    val description: String,
    var enabled: Boolean,
    val manifestVersion: Int,
    val iconDataUrl: String?,
    val popupPath: String?,
    val optionsPath: String?,
    val defaultTitle: String?,
    val hasContentScripts: Boolean,
    val contentScriptMatches: List<String>,
    val warnings: List<String>,
    /** Raw panel JSON object, embedded into the popup shim verbatim. */
    val rawJson: String,
)

class ExtensionPanelController(
    private val activity: Activity,
    private val host: Host,
) {
    interface Host {
        fun currentSpec(): AndroidAccountSessionSpec?
        /** JSON for chrome.tabs.query: the open account tab. */
        fun accountTabInfoJson(): String
        fun evalInAccountPage(script: String, callback: (String?) -> Unit)
        fun openExternalUrl(url: String)
        /** Persist + rebuild runtime + reload (Rust round-trip). */
        fun onExtensionToggle(ext: PanelExtension, enabled: Boolean)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var extensions: List<PanelExtension> = emptyList()
    private var listDialog: Dialog? = null
    private var listContainer: LinearLayout? = null
    private var listSubtitle: TextView? = null
    private var pageDialog: Dialog? = null
    private var pageWebView: WebView? = null
    private var pageExtension: PanelExtension? = null
    private var pageIsOptions: Boolean = false

    private fun t(indonesian: String, english: String): String =
        AccountSessionLanguage.textIdEn(indonesian, english)

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        activity.resources.displayMetrics,
    ).toInt()

    fun enabledCount(): Int = extensions.count { it.enabled }

    /** Replace panel data (account open / Rust push after a toggle). */
    fun updateData(panelJson: String?) {
        extensions = parsePanel(panelJson)
        if (listDialog?.isShowing == true) {
            renderList()
        }
    }

    fun dismissAll() {
        destroyPageWebView()
        pageDialog?.dismiss()
        pageDialog = null
        listDialog?.dismiss()
        listDialog = null
        listContainer = null
    }

    private fun parsePanel(panelJson: String?): List<PanelExtension> {
        if (panelJson.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(panelJson)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                // JSONObject.optString() renders JSON null as "null";
                // nullable fields must go through isNull() first.
                fun nullableString(key: String): String? =
                    if (obj.isNull(key)) null
                    else obj.optString(key).takeIf { it.isNotEmpty() }
                val matches = obj.optJSONArray("contentScriptMatches")
                val warnings = obj.optJSONArray("warnings")
                PanelExtension(
                    id = obj.optString("id"),
                    chromeId = nullableString("chromeId"),
                    name = obj.optString("name").ifEmpty { obj.optString("id") },
                    version = obj.optString("version"),
                    description = obj.optString("description"),
                    enabled = obj.optBoolean("enabled", true),
                    manifestVersion = obj.optInt("manifestVersion", 3),
                    iconDataUrl = nullableString("iconDataUrl"),
                    popupPath = nullableString("popupPath"),
                    optionsPath = nullableString("optionsPath"),
                    defaultTitle = nullableString("defaultTitle"),
                    hasContentScripts = obj.optBoolean("hasContentScripts", false),
                    contentScriptMatches = if (matches == null) {
                        emptyList()
                    } else {
                        (0 until matches.length()).map { matches.optString(it) }
                    },
                    warnings = if (warnings == null) {
                        emptyList()
                    } else {
                        (0 until warnings.length()).map { warnings.optString(it) }
                    },
                    rawJson = obj.toString(),
                )
            }.filter { it.id.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---- List dialog ----------------------------------------------------

    fun showPanel() {
        if (listDialog?.isShowing == true) return
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            text = t("Ekstensi", "Extensions")
            compoundDrawablePadding = dp(8)
            setCompoundDrawablesWithIntrinsicBounds(
                androidx.core.content.ContextCompat.getDrawable(
                    activity,
                    com.hendra.musemultiapp.session.R.drawable.ic_puzzle,
                ),
                null, null, null,
            )
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = Button(activity).apply {
            text = "✕"
            textSize = 13f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            contentDescription = t("Tutup", "Close")
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(title)
        header.addView(closeBtn)
        card.addView(header)

        listSubtitle = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#64748b"))
            setPadding(0, dp(2), 0, dp(8))
        }
        card.addView(listSubtitle)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        card.addView(scroll)

        val footer = TextView(activity).apply {
            text = t(
                "Ketuk ekstensi untuk membuka popup-nya. Menyalakan/mematikan memuat ulang halaman akun. Background service worker tidak berjalan di WebView.",
                "Tap an extension to open its popup. Turning one on/off reloads the account page. Background service workers do not run in WebView.",
            )
            textSize = 11.5f
            setTextColor(Color.parseColor("#94a3b8"))
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(footer)

        dialog.setContentView(card)
        dialog.setOnDismissListener {
            if (listDialog === dialog) {
                listDialog = null
                listContainer = null
                listSubtitle = null
            }
        }
        listDialog = dialog
        renderList()
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = (activity.resources.displayMetrics.widthPixels * 0.94).toInt()
            val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.82).toInt()
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            // Cap height so a long list scrolls instead of covering the chat.
            card.post {
                if (card.height > maxHeight) {
                    setLayout(width, maxHeight)
                }
            }
        }
    }

    private fun renderList() {
        val container = listContainer ?: return
        container.removeAllViews()
        val active = enabledCount()
        listSubtitle?.text = if (extensions.isEmpty()) {
            t("Belum ada ekstensi terpasang", "No extensions installed yet")
        } else {
            t(
                "$active dari ${extensions.size} ekstensi aktif di browser akun ini",
                "$active of ${extensions.size} extensions active in this account browser",
            )
        }
        if (extensions.isEmpty()) {
            container.addView(TextView(activity).apply {
                text = t(
                    "Pasang ekstensi (.zip/.crx atau Chrome Web Store) dari menu Saya → Ekstensi Browser, lalu buka lagi panel ini.",
                    "Install an extension (.zip/.crx or Chrome Web Store) from Me → Browser Extensions, then reopen this panel.",
                )
                textSize = 13.5f
                setTextColor(Color.parseColor("#475569"))
                setPadding(0, dp(6), 0, dp(6))
            })
            return
        }
        for (ext in extensions) {
            container.addView(buildRow(ext))
        }
    }

    private fun iconView(ext: PanelExtension, sizeDp: Int): View {
        val dataUrl = ext.iconDataUrl
        if (!dataUrl.isNullOrEmpty()) {
            try {
                val base64 = dataUrl.substringAfter("base64,", "")
                if (base64.isNotEmpty()) {
                    val bytes = Base64.decode(base64, Base64.DEFAULT)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap != null) {
                        return ImageView(activity).apply {
                            setImageBitmap(bitmap)
                            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
                            if (!ext.enabled) alpha = 0.4f
                        }
                    }
                }
            } catch (_: Exception) {
                // Fall through to the puzzle placeholder.
            }
        }
        return ImageView(activity).apply {
            setImageResource(com.hendra.musemultiapp.session.R.drawable.ic_puzzle)
            scaleType = ImageView.ScaleType.FIT_CENTER
            val inset = dp((sizeDp * 0.22f).toInt().coerceAtLeast(4))
            setPadding(inset, inset, inset, inset)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EEF2F7"))
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            if (!ext.enabled) alpha = 0.4f
        }
    }

    private fun buildRow(ext: PanelExtension): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(12), dp(10), dp(4), dp(10))
            isClickable = true
            isFocusable = true
            contentDescription = ext.name
            setOnClickListener { onExtensionTapped(ext) }
        }
        row.addView(iconView(ext, 36))
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(activity).apply {
            text = ext.name
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(if (ext.enabled) "#111827" else "#94a3b8"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val detail = buildString {
            if (ext.version.isNotEmpty()) append("v").append(ext.version)
            when {
                !ext.enabled -> append(" · ").append(t("Nonaktif", "Off"))
                ext.popupPath != null -> append(" · ").append(t("Ketuk untuk popup", "Tap for popup"))
                ext.optionsPath != null -> append(" · ").append(t("Ketuk untuk options", "Tap for options"))
                ext.hasContentScripts -> append(" · ").append(t("Content script aktif", "Content script active"))
                else -> append(" · ").append(t("Info", "Info"))
            }
        }
        texts.addView(TextView(activity).apply {
            text = detail
            textSize = 12f
            setTextColor(Color.parseColor("#64748b"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(texts)
        val toggle = Switch(activity).apply {
            minHeight = dp(44)
            minimumHeight = dp(44)
            isChecked = ext.enabled
            contentDescription = t("Aktifkan ${ext.name}", "Enable ${ext.name}")
            setOnCheckedChangeListener { _, checked ->
                if (checked != ext.enabled) {
                    ext.enabled = checked
                    host.onExtensionToggle(ext, checked)
                    renderList()
                }
            }
        }
        row.addView(toggle)
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        wrapper.addView(row)
        wrapper.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor("#E5E7EB"))
            // Inset to the text column (12 padding + 36 icon + 12 gap).
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
            ).apply { leftMargin = dp(60) }
        })
        return wrapper
    }

    private fun onExtensionTapped(ext: PanelExtension) {
        val popupPath = ext.popupPath
        val optionsPath = ext.optionsPath
        when {
            !ext.enabled -> showInfoDialog(ext)
            popupPath != null -> openExtensionPage(ext, popupPath, isOptions = false)
            optionsPath != null -> openExtensionPage(ext, optionsPath, isOptions = true)
            else -> showInfoDialog(ext)
        }
    }

    private fun showInfoDialog(ext: PanelExtension) {
        val lines = mutableListOf<String>()
        if (ext.description.isNotEmpty()) lines.add(ext.description)
        lines.add(
            t("Versi ${ext.version} · Manifest V${ext.manifestVersion}", "Version ${ext.version} · Manifest V${ext.manifestVersion}"),
        )
        lines.add(
            if (ext.enabled) t("Status: aktif", "Status: on")
            else t("Status: nonaktif — aktifkan untuk membuka popup/options", "Status: off — turn it on to open popup/options"),
        )
        if (ext.popupPath != null) lines.add("Popup: ${ext.popupPath}")
        if (ext.optionsPath != null) lines.add("Options: ${ext.optionsPath}")
        if (ext.hasContentScripts) {
            val matches = ext.contentScriptMatches.distinct().take(3).joinToString(", ")
            lines.add(t("Content script berjalan di: $matches", "Content script runs on: $matches"))
        }
        if (ext.warnings.contains("background_unsupported")) {
            lines.add(
                t(
                    "Background service worker tidak berjalan di WebView; popup & content script tetap bisa dipakai.",
                    "The background service worker does not run in WebView; popup & content script still work.",
                ),
            )
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(ext.name)
            .setMessage(lines.joinToString("\n\n"))
            .setNegativeButton(t("Tutup", "Close"), null)
        val popupPath = ext.popupPath
        if (ext.enabled && popupPath != null) {
            builder.setPositiveButton("Popup") { _, _ ->
                openExtensionPage(ext, popupPath, isOptions = false)
            }
        }
        val optionsPath = ext.optionsPath
        if (ext.enabled && optionsPath != null) {
            builder.setNeutralButton("Options") { _, _ ->
                openExtensionPage(ext, optionsPath, isOptions = true)
            }
        }
        if (!ext.enabled) {
            builder.setPositiveButton(t("Aktifkan", "Turn on")) { _, _ ->
                ext.enabled = true
                host.onExtensionToggle(ext, true)
                renderList()
            }
        }
        builder.show()
    }

    // ---- Popup / options page dialog ------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun openExtensionPage(ext: PanelExtension, pagePath: String, isOptions: Boolean) {
        val root = host.currentSpec()?.extensionsRoot
        if (root.isNullOrEmpty()) {
            Toast.makeText(
                activity,
                t(
                    "Folder ekstensi tidak diketahui; tutup dan buka lagi akun ini.",
                    "Extension folder unknown; close and reopen this account.",
                ),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        destroyPageWebView()
        pageDialog?.dismiss()
        pageExtension = ext
        pageIsOptions = isOptions

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(14).toFloat()
            }
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setBackgroundColor(Color.parseColor("#F2F5FA"))
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }
        header.addView(iconView(ext, 24))
        val headerTexts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerTexts.addView(TextView(activity).apply {
            text = ext.name + if (isOptions) " · Options" else ""
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val subtitle = ext.defaultTitle?.takeIf { it != ext.name }
            ?: if (isOptions) t("Halaman options ekstensi", "Extension options page")
            else t("Popup ekstensi", "Extension popup")
        headerTexts.addView(TextView(activity).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(Color.parseColor("#64748b"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        header.addView(headerTexts)
        val optionsPath = ext.optionsPath
        if (!isOptions && optionsPath != null) {
            header.addView(Button(activity).apply {
                text = "Options"
                textSize = 12f
                isAllCaps = false
                minWidth = dp(44)
                minimumWidth = dp(44)
                minHeight = dp(44)
                minimumHeight = dp(44)
                setOnClickListener {
                    openExtensionPage(ext, optionsPath, isOptions = true)
                }
            })
        }
        header.addView(Button(activity).apply {
            text = "↻"
            textSize = 14f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            contentDescription = t("Muat ulang popup", "Reload popup")
            setOnClickListener { pageWebView?.reload() }
        })
        header.addView(Button(activity).apply {
            text = "✕"
            textSize = 13f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(44)
            minimumHeight = dp(44)
            contentDescription = t("Tutup popup", "Close popup")
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(header)

        val webView = WebView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            if (isOptions) {
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
            }
            addJavascriptInterface(PopupBridge(ext, this), BRIDGE_NAME)
            webViewClient = ExtensionPageClient(ext, File(root))
            webChromeClient = ExtensionPageChromeClient()
        }
        pageWebView = webView
        card.addView(webView)

        dialog.setContentView(card)
        dialog.setOnDismissListener {
            if (pageDialog === dialog) {
                pageDialog = null
            }
            if (pageWebView === webView) {
                destroyPageWebView()
            }
        }
        pageDialog = dialog
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = (activity.resources.displayMetrics.widthPixels * 0.96).toInt()
            val heightFraction = if (isOptions) 0.88 else 0.72
            val height = (activity.resources.displayMetrics.heightPixels * heightFraction).toInt()
            setLayout(width, height)
            setGravity(Gravity.CENTER)
        }
        val encodedPath = pagePath.split('/').joinToString("/") { Uri.encode(it) }
        webView.loadUrl("https://$EXTENSION_HOST/${ext.id}/$encodedPath")
    }

    private fun destroyPageWebView() {
        val webView = pageWebView ?: return
        pageWebView = null
        pageExtension = null
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface(BRIDGE_NAME)
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        } catch (_: Exception) {
            // Already destroyed with its dialog.
        }
    }

    /** Serves installed extension files; everything else goes to network. */
    private inner class ExtensionPageClient(
        private val ext: PanelExtension,
        private val extensionsRoot: File,
    ) : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val url = request.url ?: return true
            if (url.host == EXTENSION_HOST) return false
            val scheme = url.scheme?.lowercase()
            if (scheme == "http" || scheme == "https") {
                // A link inside the popup opens like a new tab: system
                // browser, popup stays open behind it.
                host.openExternalUrl(url.toString())
            }
            return true
        }

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest,
        ): WebResourceResponse? {
            val url = request.url ?: return null
            if (url.host != EXTENSION_HOST) return null
            return serveExtensionFile(url)
        }

        private fun notFound(): WebResourceResponse = WebResourceResponse(
            "text/plain",
            "utf-8",
            404,
            "Not Found",
            emptyMap(),
            ByteArrayInputStream("Not found".toByteArray(Charsets.UTF_8)),
        )

        private fun serveExtensionFile(url: Uri): WebResourceResponse {
            // Path is /<extensionId>/<relative path...>; only this
            // extension's own folder is served.
            val segments = url.pathSegments ?: return notFound()
            if (segments.isEmpty()) return notFound()
            // Canonical URLs are /<extensionId>/<path>; an absolute path
            // inside the extension ("/popup.js") means its root in
            // Chrome, so serve that from this extension too.
            val relPath = if (segments[0] == ext.id) {
                segments.drop(1).joinToString("/")
            } else {
                segments.joinToString("/")
            }
            if (relPath.isEmpty()) return notFound()
            val extDir = try {
                File(extensionsRoot, ext.id).canonicalFile
            } catch (_: Exception) {
                return notFound()
            }
            val target = try {
                File(extDir, relPath).canonicalFile
            } catch (_: Exception) {
                return notFound()
            }
            if (!target.path.startsWith(extDir.path + File.separator) || !target.isFile) {
                return notFound()
            }
            if (target.length() > MAX_PAGE_FILE_BYTES) return notFound()
            val bytes = try {
                target.readBytes()
            } catch (_: Exception) {
                return notFound()
            }
            val mime = mimeForPath(relPath)
            if (mime == "text/html") {
                val html = injectShim(String(bytes, Charsets.UTF_8), ext)
                return WebResourceResponse(
                    mime,
                    "utf-8",
                    200,
                    "OK",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)),
                )
            }
            val encoding = if (mime.startsWith("text/") || mime == "application/json" ||
                mime == "application/javascript"
            ) {
                "utf-8"
            } else {
                null
            }
            return WebResourceResponse(
                mime,
                encoding,
                200,
                "OK",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(bytes),
            )
        }
    }

    private inner class ExtensionPageChromeClient : WebChromeClient() {
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?,
        ): Boolean {
            // target=_blank inside the popup: capture the URL on a
            // transient WebView and hand it to the system browser.
            val transient = WebView(activity)
            transient.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    v: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val url = request.url?.toString().orEmpty()
                    if (url.startsWith("https://") || url.startsWith("http://")) {
                        if (request.url?.host != EXTENSION_HOST) {
                            host.openExternalUrl(url)
                        }
                    }
                    return true
                }
            }
            val msg = resultMsg ?: return false
            val transport = msg.obj as? WebView.WebViewTransport ?: return false
            transport.webView = transient
            msg.sendToTarget()
            return true
        }

        override fun onJsAlert(
            view: WebView,
            url: String?,
            message: String?,
            result: JsResult,
        ): Boolean {
            AlertDialog.Builder(activity)
                .setMessage(message.orEmpty())
                .setPositiveButton("OK") { _, _ -> result.confirm() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }

        override fun onJsConfirm(
            view: WebView,
            url: String?,
            message: String?,
            result: JsResult,
        ): Boolean {
            AlertDialog.Builder(activity)
                .setMessage(message.orEmpty())
                .setPositiveButton("OK") { _, _ -> result.confirm() }
                .setNegativeButton(t("Batal", "Cancel")) { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }

        override fun onJsPrompt(
            view: WebView,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult,
        ): Boolean {
            val input = android.widget.EditText(activity).apply {
                setText(defaultValue.orEmpty())
            }
            AlertDialog.Builder(activity)
                .setMessage(message.orEmpty())
                .setView(input)
                .setPositiveButton("OK") { _, _ -> result.confirm(input.text.toString()) }
                .setNegativeButton(t("Batal", "Cancel")) { _, _ -> result.cancel() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }
    }

    /**
     * Native bridge exposed to the popup/options page as `__maamExtPopup`.
     * Only the extension's own served pages can reach it (external links
     * leave the dialog WebView), matching Chrome's extension-page trust.
     */
    private inner class PopupBridge(
        private val ext: PanelExtension,
        private val webView: WebView,
    ) {
        @JavascriptInterface
        fun tabInfo(): String {
            // Called on the WebView JS thread; tab info reads WebView/UI
            // state, so fetch it on the UI thread and wait briefly.
            var result = "{}"
            val latch = java.util.concurrent.CountDownLatch(1)
            uiHandler.post {
                result = try {
                    host.accountTabInfoJson()
                } catch (_: Exception) {
                    "{}"
                }
                latch.countDown()
            }
            try {
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return result
        }

        @JavascriptInterface
        fun sendToContent(requestId: String, messageJson: String) {
            val script = "window.__maamBrowserExtensions && " +
                "window.__maamBrowserExtensions.dispatchPopupMessage(" +
                "${JSONObject.quote(ext.id)}, ${JSONObject.quote(requestId)}, " +
                "${JSONObject.quote(messageJson)})"
            host.evalInAccountPage(script) {
                pollAccountResponse(webView, requestId, 0)
            }
        }

        @JavascriptInterface
        fun evalInTab(requestId: String, code: String) {
            val script = "window.__maamBrowserExtensions && " +
                "window.__maamBrowserExtensions.evalPopupCode(" +
                "${JSONObject.quote(requestId)}, ${JSONObject.quote(code)})"
            host.evalInAccountPage(script) {
                pollAccountResponse(webView, requestId, 0)
            }
        }

        @JavascriptInterface
        fun evalFileInTab(requestId: String, relPath: String) {
            val root = host.currentSpec()?.extensionsRoot
            val code = try {
                if (root.isNullOrEmpty()) {
                    null
                } else {
                    val extDir = File(root, ext.id).canonicalFile
                    val target = File(extDir, relPath.trimStart('/')).canonicalFile
                    if (target.path.startsWith(extDir.path + File.separator) &&
                        target.isFile && target.length() <= MAX_PAGE_FILE_BYTES
                    ) {
                        target.readText(Charsets.UTF_8)
                    } else {
                        null
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (code == null) {
                deliverToPopup(
                    webView,
                    requestId,
                    JSONObject()
                        .put("ok", false)
                        .put("error", "Extension file not found: $relPath")
                        .toString(),
                )
            } else {
                evalInTab(requestId, code)
            }
        }

        @JavascriptInterface
        fun openOptions() {
            uiHandler.post {
                val options = ext.optionsPath
                if (options != null && !pageIsOptions) {
                    openExtensionPage(ext, options, isOptions = true)
                }
            }
        }

        @JavascriptInterface
        fun openExternal(url: String) {
            if (url.startsWith("https://") || url.startsWith("http://")) {
                uiHandler.post { host.openExternalUrl(url) }
            }
        }

        @JavascriptInterface
        fun closePopup() {
            uiHandler.post { pageDialog?.dismiss() }
        }

        @JavascriptInterface
        fun reloadPopup() {
            uiHandler.post { webView.reload() }
        }
    }

    /**
     * The account page stores popup responses in
     * `__maamBrowserExtensions.responses[requestId]` (JSON string);
     * poll it through evaluateJavascript's result callback.
     */
    private fun pollAccountResponse(webView: WebView, requestId: String, attempt: Int) {
        if (attempt > 40) {
            deliverToPopup(
                webView,
                requestId,
                JSONObject()
                    .put("ok", false)
                    .put("hasListener", false)
                    .put(
                        "error",
                        "No response from the account page (content script not running there?)",
                    )
                    .toString(),
            )
            return
        }
        val quotedId = JSONObject.quote(requestId)
        val script = "(() => { const root = window.__maamBrowserExtensions; " +
            "if (!root || !root.responses || !($quotedId in root.responses)) return null; " +
            "const value = root.responses[$quotedId]; " +
            "delete root.responses[$quotedId]; return value; })()"
        host.evalInAccountPage(script) { raw ->
            val payload = decodeEvalStringResult(raw)
            if (payload != null) {
                deliverToPopup(webView, requestId, payload)
            } else {
                uiHandler.postDelayed(
                    { pollAccountResponse(webView, requestId, attempt + 1) },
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

    private fun deliverToPopup(webView: WebView, requestId: String, payloadJson: String) {
        uiHandler.post {
            if (pageWebView !== webView) return@post
            webView.evaluateJavascript(
                "window.__maamPopupDeliver && window.__maamPopupDeliver(" +
                    "${JSONObject.quote(requestId)}, ${JSONObject.quote(payloadJson)})",
                null,
            )
        }
    }

    private fun mimeForPath(path: String): String {
        return when (path.substringAfterLast('.', "").lowercase()) {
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
     * Inject the chrome.* shim as the first script of the popup/options
     * page. The extension page CSP meta (script-src 'self' by default in
     * Chrome) is stripped: it would block the shim itself, and this dialog
     * only ever serves the extension's own installed files.
     */
    private fun injectShim(html: String, ext: PanelExtension): String {
        val withoutCsp = CSP_META_REGEX.replace(html, "")
        val shim = "<script>" + buildPopupShimJs(ext) + "</script>"
        val headEnd = HEAD_OPEN_REGEX.find(withoutCsp)
        if (headEnd != null) {
            val insertAt = headEnd.range.last + 1
            return withoutCsp.substring(0, insertAt) + shim + withoutCsp.substring(insertAt)
        }
        val firstScript = withoutCsp.indexOf("<script", ignoreCase = true)
        if (firstScript >= 0) {
            return withoutCsp.substring(0, firstScript) + shim + withoutCsp.substring(firstScript)
        }
        return shim + withoutCsp
    }

    private fun buildPopupShimJs(ext: PanelExtension): String {
        // Keep the embedded JSON from closing the script tag early.
        val data = ext.rawJson.replace("</", "<\\/")
        return POPUP_SHIM_JS.replace("__MAAM_EXT_PANEL_DATA__", data)
    }

    companion object {
        private const val EXTENSION_HOST = "maam-extension.local"
        private const val BRIDGE_NAME = "__maamExtPopup"
        private const val MAX_PAGE_FILE_BYTES = 10L * 1024 * 1024
        private val CSP_META_REGEX = Regex(
            "<meta[^>]+http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>",
            RegexOption.IGNORE_CASE,
        )
        private val HEAD_OPEN_REGEX = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
    }
}

/**
 * chrome.* shim for popup/options pages. `__MAAM_EXT_PANEL_DATA__` is the
 * panel JSON object for this extension (id, manifest, i18n messages).
 * Storage uses the same localStorage namespace as the content-script shim,
 * but this dialog's origin differs from the account page origin, so values
 * persist across popup opens without being shared with content scripts.
 */
private const val POPUP_SHIM_JS = """
(() => {
  const EXT = __MAAM_EXT_PANEL_DATA__;
  const bridge = window.__maamExtPopup || null;
  const runtimeId = EXT.chromeId || EXT.id;
  const pending = Object.create(null);
  let requestSeq = 0;
  window.__maamPopupDeliver = (requestId, payloadJson) => {
    const entry = pending[requestId];
    if (!entry) return;
    delete pending[requestId];
    let payload = null;
    try { payload = JSON.parse(payloadJson); } catch (_) {}
    entry(payload || { ok: false, error: 'Invalid response from account page' });
  };
  function bridgeRequest(invoke) {
    return new Promise((resolve) => {
      if (!bridge) { resolve({ ok: false, error: 'Native bridge unavailable' }); return; }
      const requestId = 'req-' + (++requestSeq) + '-' + Date.now();
      pending[requestId] = resolve;
      try { invoke(requestId); } catch (err) {
        delete pending[requestId];
        resolve({ ok: false, error: String((err && err.message) || err) });
      }
      setTimeout(() => {
        if (pending[requestId]) {
          delete pending[requestId];
          resolve({ ok: false, hasListener: false, error: 'Timed out waiting for the account page' });
        }
      }, 6000);
    });
  }
  function finish(value, callback) {
    if (typeof callback === 'function') {
      queueMicrotask(() => { try { callback(value); } catch (_) {} });
    }
    return Promise.resolve(value);
  }
  function makeEvent() {
    const fns = [];
    return {
      addListener(fn) { if (typeof fn === 'function' && !fns.includes(fn)) fns.push(fn); },
      removeListener(fn) { const i = fns.indexOf(fn); if (i >= 0) fns.splice(i, 1); },
      hasListener(fn) { return fns.includes(fn); },
      hasListeners() { return fns.length > 0; },
      _fire() { for (const fn of fns.slice()) { try { fn.apply(null, arguments); } catch (_) {} } },
    };
  }
  const storageChanged = makeEvent();
  function makeStorageArea(area) {
    const ns = '__maam_ext_storage__' + area + '__' + EXT.id;
    const readAll = () => {
      try {
        const parsed = JSON.parse(localStorage.getItem(ns) || '{}');
        return parsed && typeof parsed === 'object' ? parsed : {};
      } catch (_) { return {}; }
    };
    const writeAll = (obj, changes) => {
      try { localStorage.setItem(ns, JSON.stringify(obj)); } catch (_) {}
      if (changes && Object.keys(changes).length > 0) {
        storageChanged._fire(changes, area);
      }
    };
    return {
      get(keys, callback) {
        const all = readAll();
        let result = {};
        if (keys == null) result = all;
        else if (typeof keys === 'string') { if (keys in all) result[keys] = all[keys]; }
        else if (Array.isArray(keys)) { for (const k of keys) if (k in all) result[k] = all[k]; }
        else if (typeof keys === 'object') {
          for (const k of Object.keys(keys)) result[k] = k in all ? all[k] : keys[k];
        }
        return finish(result, callback);
      },
      set(items, callback) {
        const all = readAll();
        const changes = {};
        if (items && typeof items === 'object') {
          for (const k of Object.keys(items)) {
            changes[k] = { oldValue: all[k], newValue: items[k] };
            all[k] = items[k];
          }
          writeAll(all, changes);
        }
        return finish(undefined, callback);
      },
      remove(keys, callback) {
        const all = readAll();
        const changes = {};
        for (const k of (Array.isArray(keys) ? keys : [keys])) {
          changes[k] = { oldValue: all[k] };
          delete all[k];
        }
        writeAll(all, changes);
        return finish(undefined, callback);
      },
      clear(callback) {
        const all = readAll();
        const changes = {};
        for (const k of Object.keys(all)) changes[k] = { oldValue: all[k] };
        writeAll({}, changes);
        return finish(undefined, callback);
      },
      getBytesInUse(keys, callback) {
        let size = 0;
        try { size = (localStorage.getItem(ns) || '').length; } catch (_) {}
        return finish(size, callback);
      },
      setAccessLevel(options, callback) { return finish(undefined, callback); },
    };
  }
  function tabInfo() {
    try {
      const parsed = JSON.parse(bridge ? bridge.tabInfo() : 'null');
      if (parsed && typeof parsed === 'object') return parsed;
    } catch (_) {}
    return { id: 1, windowId: 1, active: true, currentWindow: true, url: '', title: '' };
  }
  function sendMessageToContent(message, callback) {
    const promise = bridgeRequest((requestId) => {
      bridge.sendToContent(requestId, JSON.stringify(message === undefined ? null : message));
    }).then((payload) => {
      if (!payload || payload.hasListener === false || payload.ok === false) {
        runtime.lastError = {
          message: (payload && payload.error) ||
            'Could not establish connection. Receiving end does not exist.',
        };
        if (typeof callback === 'function') {
          try { callback(undefined); } catch (_) {}
          runtime.lastError = null;
          return undefined;
        }
        const err = new Error(runtime.lastError.message);
        runtime.lastError = null;
        throw err;
      }
      runtime.lastError = null;
      const response = payload.response === null ? undefined : payload.response;
      if (typeof callback === 'function') {
        try { callback(response); } catch (_) {}
      }
      return response;
    });
    // Callback-style callers must not see unhandled rejections.
    if (typeof callback === 'function') promise.catch(() => {});
    return promise;
  }
  function executeInTab(code, callback, wrapResult) {
    const promise = bridgeRequest((requestId) => {
      bridge.evalInTab(requestId, String(code));
    }).then((payload) => {
      if (!payload || payload.ok === false) {
        runtime.lastError = { message: (payload && payload.error) || 'Script execution failed' };
        if (typeof callback === 'function') {
          try { callback(undefined); } catch (_) {}
          runtime.lastError = null;
          return undefined;
        }
        const err = new Error(runtime.lastError.message);
        runtime.lastError = null;
        throw err;
      }
      runtime.lastError = null;
      const value = wrapResult
        ? [{ frameId: 0, result: payload.result === null ? undefined : payload.result }]
        : (payload.result === null ? undefined : payload.result);
      if (typeof callback === 'function') {
        try { callback(value); } catch (_) {}
      }
      return value;
    });
    if (typeof callback === 'function') promise.catch(() => {});
    return promise;
  }
  const runtime = {
    id: runtimeId,
    lastError: null,
    getURL(path) {
      const clean = String(path || '').replace(/^\/+/, '');
      return 'https://maam-extension.local/' + EXT.id + '/' +
        clean.split('/').map(encodeURIComponent).join('/');
    },
    getManifest() { return EXT.manifest || { name: EXT.name, version: EXT.version }; },
    sendMessage() {
      const args = Array.prototype.slice.call(arguments);
      let callback = null;
      if (typeof args[args.length - 1] === 'function') callback = args.pop();
      // No background worker exists; messages are delivered to the
      // content script's onMessage listeners in the open account tab.
      const message = args.length > 1 ? args[1] : args[0];
      return sendMessageToContent(message, callback);
    },
    onMessage: makeEvent(),
    onMessageExternal: makeEvent(),
    onConnect: makeEvent(),
    onConnectExternal: makeEvent(),
    onInstalled: makeEvent(),
    onStartup: makeEvent(),
    connect() {
      throw new Error('chrome.runtime.connect is not supported in the Multi Muse WebView subset (no background worker)');
    },
    openOptionsPage(callback) {
      if (EXT.optionsPath && bridge) bridge.openOptions();
      return finish(undefined, callback);
    },
    reload() { if (bridge) bridge.reloadPopup(); },
    getPlatformInfo(callback) {
      return finish({ os: 'android', arch: 'arm', nacl_arch: 'arm' }, callback);
    },
  };
  const messages = EXT.messages || {};
  function badgeStub() {
    let badgeText = '';
    let title = EXT.defaultTitle || EXT.name || '';
    return {
      setBadgeText(details, callback) {
        badgeText = details && details.text ? String(details.text) : '';
        return finish(undefined, callback);
      },
      getBadgeText(details, callback) { return finish(badgeText, callback); },
      setBadgeBackgroundColor(details, callback) { return finish(undefined, callback); },
      setTitle(details, callback) {
        title = details && details.title ? String(details.title) : title;
        return finish(undefined, callback);
      },
      getTitle(details, callback) { return finish(title, callback); },
      setIcon(details, callback) { return finish(undefined, callback); },
      setPopup(details, callback) { return finish(undefined, callback); },
      getPopup(details, callback) { return finish(EXT.popupPath || '', callback); },
      enable(tabId, callback) { return finish(undefined, callback); },
      disable(tabId, callback) { return finish(undefined, callback); },
      onClicked: makeEvent(),
    };
  }
  const action = badgeStub();
  const shim = {
    runtime,
    storage: {
      local: makeStorageArea('local'),
      sync: makeStorageArea('sync'),
      session: makeStorageArea('session'),
      onChanged: storageChanged,
    },
    i18n: {
      getMessage(key, substitutions) {
        const template = messages[key];
        if (typeof template !== 'string') return '';
        const subs = substitutions == null ? []
          : Array.isArray(substitutions) ? substitutions : [substitutions];
        return template.replace(/\u0024\u0024|\u0024([1-9])/g, (whole, index) => {
          if (whole.length === 2 && whole[1] === whole[0]) return whole[0];
          const value = subs[Number(index) - 1];
          return value == null ? '' : String(value);
        });
      },
      getUILanguage() { return navigator.language || 'id'; },
      getAcceptLanguages(callback) {
        const langs = navigator.languages
          ? Array.from(navigator.languages) : [navigator.language || 'id'];
        return finish(langs, callback);
      },
    },
    tabs: {
      query(queryInfo, callback) {
        return finish([tabInfo()], callback);
      },
      getCurrent(callback) {
        // Popup/options pages are not tabs in Chrome either.
        return finish(undefined, callback);
      },
      get(tabId, callback) { return finish(tabInfo(), callback); },
      sendMessage(tabId, message, options, callback) {
        if (typeof options === 'function') callback = options;
        return sendMessageToContent(message, callback);
      },
      create(createProperties, callback) {
        const url = createProperties && createProperties.url
          ? String(createProperties.url) : '';
        if (url && bridge) {
          if (url.startsWith('chrome-extension://') || url.startsWith('https://maam-extension.local/')) {
            const rel = url.replace(/^chrome-extension:\/\/[^/]+\//, '')
              .replace(/^https:\/\/maam-extension\.local\/[^/]+\//, '');
            if (EXT.optionsPath && rel === EXT.optionsPath) bridge.openOptions();
            else if (url.startsWith('http')) bridge.openExternal(url);
          } else {
            bridge.openExternal(url);
          }
        }
        return finish(tabInfo(), callback);
      },
      update(tabId, updateProperties, callback) {
        if (typeof tabId === 'object') { callback = updateProperties; updateProperties = tabId; }
        const url = updateProperties && updateProperties.url
          ? String(updateProperties.url) : '';
        if (url && bridge) bridge.openExternal(url);
        return finish(tabInfo(), callback);
      },
      reload(tabId, reloadProperties, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return executeInTab('location.reload()', callback, false);
      },
      executeScript(tabId, details, callback) {
        if (typeof tabId === 'object') { callback = details; details = tabId; }
        details = details || {};
        if (details.file) {
          const promise = bridgeRequest((requestId) => {
            bridge.evalFileInTab(requestId, String(details.file));
          }).then((payload) => {
            const value = payload && payload.ok
              ? [payload.result === null ? undefined : payload.result] : undefined;
            if (typeof callback === 'function') {
              try { callback(value); } catch (_) {}
            }
            return value;
          });
          if (typeof callback === 'function') promise.catch(() => {});
          return promise;
        }
        const code = details.code ? String(details.code) : '';
        return executeInTab(code, callback, false)
          .then((value) => (Array.isArray(value) ? value : [value]));
      },
      onUpdated: makeEvent(),
      onActivated: makeEvent(),
      onRemoved: makeEvent(),
    },
    scripting: {
      executeScript(injection, callback) {
        injection = injection || {};
        if (Array.isArray(injection.files) && injection.files.length > 0) {
          // Run files sequentially in the account page.
          let chain = Promise.resolve([{ frameId: 0, result: undefined }]);
          for (const file of injection.files) {
            chain = chain.then(() => bridgeRequest((requestId) => {
              bridge.evalFileInTab(requestId, String(file));
            }).then((payload) => {
              if (!payload || payload.ok === false) {
                throw new Error((payload && payload.error) || 'Script file failed: ' + file);
              }
              return [{ frameId: 0, result: payload.result === null ? undefined : payload.result }];
            }));
          }
          if (typeof callback === 'function') {
            chain.then((value) => { try { callback(value); } catch (_) {} }, () => {
              runtime.lastError = { message: 'Script execution failed' };
              try { callback(undefined); } catch (_) {}
              runtime.lastError = null;
            });
            chain.catch(() => {});
          }
          return chain;
        }
        if (typeof injection.func === 'function') {
          const argsJson = JSON.stringify(injection.args || []);
          const code = '(' + injection.func.toString() + ').apply(null, ' + argsJson + ')';
          return executeInTab(code, callback, true);
        }
        return finish([{ frameId: 0, result: undefined }], callback);
      },
      insertCSS(injection, callback) {
        const css = injection && injection.css ? String(injection.css) : '';
        const code = '(() => { const s = document.createElement("style");' +
          ' s.setAttribute("data-maam-extension", ' + JSON.stringify(EXT.id) + ');' +
          ' s.textContent = ' + JSON.stringify(css) + ';' +
          ' (document.head || document.documentElement).appendChild(s); })()';
        return executeInTab(code, callback, false).then(() => undefined);
      },
      removeCSS(injection, callback) { return finish(undefined, callback); },
    },
    action,
    browserAction: action,
    pageAction: action,
    windows: {
      getCurrent(getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return finish({ id: 1, focused: true, type: 'normal', tabs: [tabInfo()] }, callback);
      },
      create(createData, callback) {
        const url = createData && createData.url ? String(createData.url) : '';
        if (url && bridge) bridge.openExternal(url);
        return finish({ id: 1, focused: true, type: 'normal' }, callback);
      },
      onFocusChanged: makeEvent(),
      onRemoved: makeEvent(),
    },
    extension: {
      getURL: runtime.getURL,
      getViews() { return [window]; },
      getBackgroundPage(callback) { return finish(null, callback); },
      inIncognitoContext: false,
      isAllowedIncognitoAccess(callback) { return finish(false, callback); },
      isAllowedFileSchemeAccess(callback) { return finish(false, callback); },
    },
    permissions: {
      contains(permissions, callback) { return finish(true, callback); },
      request(permissions, callback) { return finish(true, callback); },
      getAll(callback) {
        const manifest = EXT.manifest || {};
        return finish({
          permissions: manifest.permissions || [],
          origins: manifest.host_permissions || [],
        }, callback);
      },
      onAdded: makeEvent(),
      onRemoved: makeEvent(),
    },
    management: {
      getSelf(callback) {
        return finish({
          id: runtimeId,
          name: EXT.name,
          version: EXT.version,
          enabled: true,
          type: 'extension',
          installType: 'development',
        }, callback);
      },
      get(id, callback) { return shim.management.getSelf(callback); },
      getAll(callback) {
        return shim.management.getSelf((self) => {
          if (typeof callback === 'function') callback([self]);
        });
      },
    },
    alarms: {
      create() {},
      get(name, callback) { return finish(undefined, callback); },
      getAll(callback) { return finish([], callback); },
      clear(name, callback) { return finish(false, callback); },
      clearAll(callback) { return finish(false, callback); },
      onAlarm: makeEvent(),
    },
    contextMenus: {
      create(properties, callback) { return finish(undefined, callback); },
      update(id, properties, callback) { return finish(undefined, callback); },
      remove(id, callback) { return finish(undefined, callback); },
      removeAll(callback) { return finish(undefined, callback); },
      onClicked: makeEvent(),
    },
    notifications: {
      create(id, options, callback) {
        if (typeof id === 'object') { callback = options; options = id; }
        const title = options && options.title ? String(options.title) : EXT.name;
        const message = options && options.message ? String(options.message) : '';
        try { alert(title + (message ? '\n' + message : '')); } catch (_) {}
        return finish('maam-notification', callback);
      },
      clear(id, callback) { return finish(true, callback); },
      onClicked: makeEvent(),
      onClosed: makeEvent(),
    },
    declarativeNetRequest: {
      getDynamicRules(callback) { return finish([], callback); },
      getSessionRules(callback) { return finish([], callback); },
      updateDynamicRules(options, callback) { return finish(undefined, callback); },
      updateSessionRules(options, callback) { return finish(undefined, callback); },
      getEnabledRulesets(callback) { return finish([], callback); },
      updateEnabledRulesets(options, callback) { return finish(undefined, callback); },
    },
    webRequest: {
      onBeforeRequest: makeEvent(),
      onBeforeSendHeaders: makeEvent(),
      onHeadersReceived: makeEvent(),
      onCompleted: makeEvent(),
      onErrorOccurred: makeEvent(),
    },
    cookies: {
      get(details, callback) { return finish(null, callback); },
      getAll(details, callback) { return finish([], callback); },
      set(details, callback) { return finish(null, callback); },
      remove(details, callback) { return finish(null, callback); },
      onChanged: makeEvent(),
    },
    identity: {
      getAuthToken(details, callback) {
        runtime.lastError = { message: 'chrome.identity is not supported in the Multi Muse WebView subset' };
        if (typeof callback === 'function') {
          queueMicrotask(() => { try { callback(undefined); } catch (_) {} runtime.lastError = null; });
        }
        return Promise.reject(new Error(runtime.lastError.message));
      },
    },
  };
  window.chrome = shim;
  window.browser = shim;
  const originalClose = typeof window.close === 'function'
    ? window.close.bind(window) : null;
  window.close = () => {
    if (bridge && bridge.closePopup) bridge.closePopup();
    else if (originalClose) originalClose();
  };
})();
"""
