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
import android.webkit.WebResourceError
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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
 * WebView that serves the installed files from `extensionsRoot`. Like a
 * desktop browser, the list and the popup are small windows anchored to
 * the top end under the toolbar (width `min(360dp, screen - 24dp)`,
 * height follows the popup content up to a cap, then scrolls); only the
 * options page keeps a large centered window.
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
 * localStorage), and APIs beyond the shim stubs do not exist. Extensions
 * whose manifest declares a background (`hasBackground` from Rust) get a
 * visible notice in the popup — their popup may spin forever waiting for
 * that background — with Options/homepage/reload fallbacks, plus a
 * loading-timeout bar if the page is still not settled after
 * [POPUP_LOAD_TIMEOUT_MS].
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
    /** Manifest declares background.service_worker/scripts/page. */
    val hasBackground: Boolean,
    val backgroundKind: String?,
    /** Manifest homepage_url or install source (https only, from Rust). */
    val homepageUrl: String?,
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
    private var pageProgress: ProgressBar? = null
    private var pageTimeoutBar: View? = null
    private var pageTimeoutText: TextView? = null
    private var pageFinished: Boolean = false
    private var pageWidthPx: Int = 0
    private var pageMaxHeightPx: Int = 0
    private var pageTimeoutRunnable: Runnable? = null

    private fun t(indonesian: String, english: String): String =
        AccountSessionLanguage.textIdEn(indonesian, english)

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        activity.resources.displayMetrics,
    ).toInt()

    /**
     * Browser-style popup geometry: at most 360dp wide (the width Chrome
     * popups are designed for), always leaving a 12dp margin on each side
     * so the account page stays visible around it.
     */
    private fun popupWidthPx(): Int {
        val screen = activity.resources.displayMetrics.widthPixels
        return minOf(dp(360), screen - dp(24)).coerceAtLeast(dp(240))
    }

    /** Top offset so the window hangs below the account toolbar. */
    private fun popupTopOffsetPx(): Int = dp(60)

    private fun popupMaxHeightPx(): Int {
        val screen = activity.resources.displayMetrics.heightPixels
        return minOf(dp(600), screen - popupTopOffsetPx() - dp(16))
            .coerceAtLeast(dp(240))
    }

    /**
     * Anchor a dialog window to the top end (right in LTR) under the
     * toolbar, like a browser extension popup, instead of centering a
     * near-full-screen panel.
     */
    private fun anchorTopEnd(dialog: Dialog, widthPx: Int, heightPx: Int) {
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // Browser popups do not dim the page behind them; keep only a
            // hint of dim so the anchored window still reads as a popup.
            setDimAmount(0.15f)
            setLayout(widthPx, heightPx)
            setGravity(Gravity.TOP or Gravity.END)
            attributes = attributes.apply {
                // With END gravity, x offsets inward from the end edge.
                x = dp(12)
                y = popupTopOffsetPx()
            }
        }
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            minWidth = dp(44)
            minimumWidth = dp(44)
            minHeight = dp(40)
            minimumHeight = dp(40)
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { onClick() }
        }

    fun enabledCount(): Int = extensions.count { it.enabled }

    /** Replace panel data (account open / Rust push after a toggle). */
    fun updateData(panelJson: String?) {
        extensions = parsePanel(panelJson)
        if (listDialog?.isShowing == true) {
            renderList()
        }
    }

    fun dismissAll() {
        cancelPageTimeout()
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
                    hasBackground = obj.optBoolean("hasBackground", false) ||
                        (obj.optJSONArray("warnings")?.let { arr ->
                            (0 until arr.length()).any {
                                arr.optString(it) == "background_unsupported"
                            }
                        } ?: false),
                    backgroundKind = nullableString("backgroundKind"),
                    homepageUrl = nullableString("homepageUrl"),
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
        // Small window anchored top-end under the toolbar, like a browser
        // extension menu; cap height so a long list scrolls inside it.
        val width = popupWidthPx()
        val maxHeight = popupMaxHeightPx()
        anchorTopEnd(dialog, width, ViewGroup.LayoutParams.WRAP_CONTENT)
        card.post {
            if (card.height > maxHeight) {
                anchorTopEnd(dialog, width, maxHeight)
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
        if (ext.hasBackground || ext.warnings.contains("background_unsupported")) {
            lines.add(
                t(
                    "Background service worker tidak berjalan di WebView, jadi popup bisa loading terus dan fitur yang bergantung padanya (mis. proxy/VPN) tidak aktif. Content script tetap bisa dipakai.",
                    "The background service worker does not run in WebView, so the popup may keep loading and features that depend on it (e.g. proxy/VPN) stay inactive. Content scripts still work.",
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
        cancelPageTimeout()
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
            setOnClickListener { reloadPage() }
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

        // Honest background notice: a popup waiting on its MV3 service
        // worker (Urban VPN etc.) would otherwise spin forever with no
        // explanation. Fallbacks stay one tap away.
        if (!isOptions && ext.hasBackground) {
            card.addView(buildFallbackBar(
                ext,
                isOptions,
                t(
                    "Ekstensi ini butuh background service worker, yang tidak berjalan di WebView. Popup bisa loading terus dan fitur proxy/VPN-nya tidak aktif di sini.",
                    "This extension needs its background service worker, which does not run in WebView. The popup may keep loading and its proxy/VPN features stay inactive here.",
                ),
            ))
        }
        val timeoutText = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#92400e"))
        }
        pageTimeoutText = timeoutText
        val timeoutBar = buildFallbackBar(ext, isOptions, null, timeoutText)
        timeoutBar.visibility = View.GONE
        pageTimeoutBar = timeoutBar
        card.addView(timeoutBar)

        val progress = ProgressBar(
            activity, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3),
            )
        }
        pageProgress = progress
        card.addView(progress)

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
            // Popup viewport: Chrome sizes the popup window to the page
            // (usually 300-400 CSS px) at scale 1. The old dialog left
            // useWideViewPort off for popups, so pages without a viewport
            // meta laid out against a default wide viewport and rendered
            // shrunk/cut in the narrow window. Honour the injected
            // width=device-width meta at initial scale 1 instead, and do
            // not let system font scaling squeeze the fixed-size layout.
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = isOptions
            settings.textZoom = 100
            settings.setSupportZoom(isOptions)
            settings.builtInZoomControls = isOptions
            settings.displayZoomControls = false
            addJavascriptInterface(PopupBridge(ext, this), BRIDGE_NAME)
            webViewClient = ExtensionPageClient(ext, File(root), isOptions)
            webChromeClient = ExtensionPageChromeClient()
        }
        pageWebView = webView
        pageFinished = false
        card.addView(webView)

        dialog.setContentView(card)
        dialog.setOnDismissListener {
            cancelPageTimeout()
            if (pageDialog === dialog) {
                pageDialog = null
            }
            if (pageWebView === webView) {
                destroyPageWebView()
            }
        }
        pageDialog = dialog
        dialog.show()
        if (isOptions) {
            // Options pages are full pages in Chrome too: keep them large
            // and centered so forms stay usable.
            pageWidthPx = (activity.resources.displayMetrics.widthPixels * 0.94).toInt()
            pageMaxHeightPx =
                (activity.resources.displayMetrics.heightPixels * 0.88).toInt()
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(pageWidthPx, pageMaxHeightPx)
                setGravity(Gravity.CENTER)
            }
        } else {
            // Small popup anchored top-end under the toolbar; the shim
            // reports content height and the window then hugs it (capped,
            // scrolling inside) like a browser popup.
            pageWidthPx = popupWidthPx()
            pageMaxHeightPx = popupMaxHeightPx()
            anchorTopEnd(
                dialog,
                pageWidthPx,
                minOf(dp(440), pageMaxHeightPx),
            )
        }
        val encodedPath = pagePath.split('/').joinToString("/") { Uri.encode(it) }
        schedulePageTimeout(ext)
        webView.loadUrl("https://$EXTENSION_HOST/${ext.id}/$encodedPath")
    }

    /**
     * Amber notice bar with the fallbacks that can still work without a
     * background: options page, extension homepage, reload.
     */
    private fun buildFallbackBar(
        ext: PanelExtension,
        isOptions: Boolean,
        message: String?,
        messageView: TextView? = null,
    ): LinearLayout {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FFFBEB"))
            setPadding(dp(12), dp(8), dp(8), dp(4))
        }
        val text = messageView ?: TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#92400e"))
        }
        if (message != null) text.text = message
        bar.addView(text)
        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val optionsPath = ext.optionsPath
        if (!isOptions && optionsPath != null) {
            buttons.addView(smallButton("Options") {
                openExtensionPage(ext, optionsPath, isOptions = true)
            })
        }
        val homepage = ext.homepageUrl
        if (!homepage.isNullOrEmpty()) {
            buttons.addView(smallButton(t("Situs ekstensi", "Extension site")) {
                host.openExternalUrl(homepage)
            })
        }
        buttons.addView(smallButton(t("Muat ulang", "Reload")) { reloadPage() })
        bar.addView(buttons)
        return bar
    }

    private fun reloadPage() {
        val ext = pageExtension ?: return
        pageFinished = false
        pageTimeoutBar?.visibility = View.GONE
        pageProgress?.visibility = View.VISIBLE
        schedulePageTimeout(ext)
        pageWebView?.reload()
    }

    private fun cancelPageTimeout() {
        pageTimeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        pageTimeoutRunnable = null
    }

    /**
     * If the popup still has not settled after the timeout — page never
     * finished, or it finished but the app inside is presumably still
     * waiting on its background — surface reload + fallbacks instead of
     * an endless spinner.
     */
    private fun schedulePageTimeout(ext: PanelExtension) {
        cancelPageTimeout()
        val runnable = Runnable {
            if (pageDialog?.isShowing != true || pageExtension !== ext) return@Runnable
            if (pageFinished && !ext.hasBackground) return@Runnable
            pageProgress?.visibility = View.GONE
            pageTimeoutText?.text = if (!pageFinished) {
                t(
                    "Popup belum selesai dimuat setelah ${POPUP_LOAD_TIMEOUT_MS / 1000} detik.",
                    "The popup has not finished loading after ${POPUP_LOAD_TIMEOUT_MS / 1000} seconds.",
                )
            } else {
                t(
                    "Popup masih loading setelah ${POPUP_LOAD_TIMEOUT_MS / 1000} detik — kemungkinan menunggu background service worker yang tidak berjalan di WebView.",
                    "The popup is still loading after ${POPUP_LOAD_TIMEOUT_MS / 1000} seconds — it is probably waiting for the background service worker, which does not run in WebView.",
                )
            }
            pageTimeoutBar?.visibility = View.VISIBLE
        }
        pageTimeoutRunnable = runnable
        uiHandler.postDelayed(runnable, POPUP_LOAD_TIMEOUT_MS)
    }

    /** Shim-reported popup content height (CSS px == dp at scale 1). */
    fun onPopupContentHeight(cssPx: Int) {
        if (pageIsOptions) return
        val dialog = pageDialog ?: return
        if (!dialog.isShowing || cssPx <= 0) return
        val webView = pageWebView ?: return
        val card = webView.parent as? View ?: return
        val chromePx = (card.height - webView.height).coerceAtLeast(0)
        val desired = (chromePx + dp(cssPx))
            .coerceIn(dp(240), pageMaxHeightPx.coerceAtLeast(dp(240)))
        val current = dialog.window?.attributes?.height ?: return
        if (kotlin.math.abs(current - desired) > dp(4)) {
            anchorTopEnd(dialog, pageWidthPx, desired)
        }
    }

    private fun destroyPageWebView() {
        cancelPageTimeout()
        pageProgress = null
        pageTimeoutBar = null
        pageTimeoutText = null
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
        private val isOptions: Boolean,
    ) : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            if (pageWebView === view) {
                pageFinished = false
                pageProgress?.visibility = View.VISIBLE
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (pageWebView === view) {
                pageFinished = true
                pageProgress?.visibility = View.GONE
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            // Main-frame failure: show reload/fallbacks now, not after
            // the loading timeout.
            if (pageWebView === view && request.isForMainFrame) {
                pageFinished = true
                pageProgress?.visibility = View.GONE
                pageTimeoutText?.text = t(
                    "Popup gagal dimuat (${error.description}). Coba muat ulang.",
                    "The popup failed to load (${error.description}). Try reloading.",
                )
                pageTimeoutBar?.visibility = View.VISIBLE
            }
        }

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
                val html = injectShim(String(bytes, Charsets.UTF_8), ext, isOptions)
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
        fun reportContentHeight(cssPx: Int) {
            uiHandler.post {
                if (pageWebView === webView) onPopupContentHeight(cssPx)
            }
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
    private fun injectShim(html: String, ext: PanelExtension, isOptions: Boolean): String {
        val withoutCsp = CSP_META_REGEX.replace(html, "")
        // Viewport: extension popups are desktop pages (300-400 CSS px,
        // usually no viewport meta). Without one, Android WebView lays
        // them out on a wide default viewport and the content renders
        // shrunk/narrow or cut in the small popup window. Force
        // width=device-width at scale 1 (replacing any meta the page
        // shipped) so 1 CSS px == 1dp in the anchored window; the shim
        // additionally zooms fixed-width bodies down to fit instead of
        // clipping them. Options pages only get a meta when missing.
        val viewport = "<meta name=\"viewport\" " +
            "content=\"width=device-width, initial-scale=1\">"
        val fitStyle = if (isOptions) {
            ""
        } else {
            "<style>html,body{max-width:100%;overflow-x:hidden}" +
                "*,*::before,*::after{box-sizing:border-box}" +
                "img,video,canvas,svg{max-width:100%}</style>"
        }
        val page = if (isOptions) {
            withoutCsp
        } else {
            VIEWPORT_META_REGEX.replace(withoutCsp, "")
        }
        val headPrefix = (if (isOptions &&
            VIEWPORT_META_REGEX.containsMatchIn(page)
        ) {
            ""
        } else {
            viewport
        }) + fitStyle + "<script>" + buildPopupShimJs(ext, isOptions) + "</script>"
        // Insert inside <head> (never before the doctype, which would
        // trigger quirks mode); fall back to after <html>, then before
        // the first script.
        val headEnd = HEAD_OPEN_REGEX.find(page)
        if (headEnd != null) {
            val insertAt = headEnd.range.last + 1
            return page.substring(0, insertAt) + headPrefix + page.substring(insertAt)
        }
        val htmlEnd = HTML_OPEN_REGEX.find(page)
        if (htmlEnd != null) {
            val insertAt = htmlEnd.range.last + 1
            return page.substring(0, insertAt) + headPrefix + page.substring(insertAt)
        }
        val firstScript = page.indexOf("<script", ignoreCase = true)
        if (firstScript >= 0) {
            return page.substring(0, firstScript) + headPrefix +
                page.substring(firstScript)
        }
        return headPrefix + page
    }

    private fun buildPopupShimJs(ext: PanelExtension, isOptions: Boolean): String {
        // Keep the embedded JSON from closing the script tag early.
        val data = ext.rawJson.replace("</", "<\\/")
        return POPUP_SHIM_JS
            .replace("__MAAM_EXT_PANEL_DATA__", data)
            .replace("__MAAM_IS_POPUP__", if (isOptions) "false" else "true")
    }

    companion object {
        private const val EXTENSION_HOST = "maam-extension.local"
        private const val BRIDGE_NAME = "__maamExtPopup"
        private const val MAX_PAGE_FILE_BYTES = 10L * 1024 * 1024
        private const val POPUP_LOAD_TIMEOUT_MS = 12_000L
        private val CSP_META_REGEX = Regex(
            "<meta[^>]+http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>",
            RegexOption.IGNORE_CASE,
        )
        private val HEAD_OPEN_REGEX = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
        private val HTML_OPEN_REGEX = Regex("<html[^>]*>", RegexOption.IGNORE_CASE)
        private val VIEWPORT_META_REGEX = Regex(
            "<meta[^>]+name\\s*=\\s*[\"'']?viewport[\"'']?[^>]*>",
            RegexOption.IGNORE_CASE,
        )
    }
}

/**
 * chrome.* shim for popup/options pages. `__MAAM_EXT_PANEL_DATA__` is the
 * panel JSON object for this extension (id, manifest, i18n messages);
 * `__MAAM_IS_POPUP__` enables the popup fit/height reporting. APIs that
 * cannot work without a background fail Chrome-style (lastError /
 * rejected promise / disconnecting Port) rather than throwing or never
 * calling back, which is what left popups spinning.
 * Storage uses the same localStorage namespace as the content-script shim,
 * but this dialog's origin differs from the account page origin, so values
 * persist across popup opens without being shared with content scripts.
 */
private const val POPUP_SHIM_JS = """
(() => {
  const EXT = __MAAM_EXT_PANEL_DATA__;
  const IS_POPUP = __MAAM_IS_POPUP__;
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
  // APIs that genuinely cannot work here fail the Chrome way: callback
  // invoked with runtime.lastError set, or a rejected promise when the
  // caller used the promise form. Throwing synchronously (or never
  // calling back) is what leaves popups spinning forever.
  function failApi(message, callback) {
    runtime.lastError = { message };
    if (typeof callback === 'function') {
      const promise = Promise.resolve(undefined);
      queueMicrotask(() => {
        try { callback(undefined); } catch (_) {}
        runtime.lastError = null;
      });
      return promise;
    }
    const err = new Error(message);
    runtime.lastError = null;
    return Promise.reject(err);
  }
  function makeSetting(defaultValue) {
    let value = defaultValue;
    return {
      get(details, callback) {
        if (typeof details === 'function') callback = details;
        return finish({ value, levelOfControl: 'not_controllable' }, callback);
      },
      set(details, callback) {
        if (details && 'value' in details) value = details.value;
        return finish(undefined, callback);
      },
      clear(details, callback) {
        if (typeof details === 'function') callback = details;
        value = defaultValue;
        return finish(undefined, callback);
      },
      onChange: makeEvent(),
    };
  }
  // No background exists to connect to. Return a Port that disconnects
  // on the next tick with lastError set, like Chrome does when the
  // receiving end is missing, instead of throwing synchronously.
  function makeDisconnectedPort(name) {
    const onMessage = makeEvent();
    const onDisconnect = makeEvent();
    let disconnected = false;
    const port = {
      name: name || '',
      sender: { id: runtimeId, url: location.href },
      error: null,
      postMessage() {},
      disconnect() { disconnected = true; },
      onMessage,
      onDisconnect,
    };
    queueMicrotask(() => {
      if (disconnected) return;
      disconnected = true;
      runtime.lastError = {
        message: 'Could not establish connection. Receiving end does not exist.',
      };
      port.error = runtime.lastError;
      onDisconnect._fire(port);
      runtime.lastError = null;
    });
    return port;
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
      getKeys(callback) { return finish(Object.keys(readAll()), callback); },
      onChanged: storageChanged,
      QUOTA_BYTES: 10485760,
      QUOTA_BYTES_PER_ITEM: 8192,
      MAX_ITEMS: 512,
      MAX_WRITE_OPERATIONS_PER_HOUR: 1800,
      MAX_WRITE_OPERATIONS_PER_MINUTE: 120,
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
    onSuspend: makeEvent(),
    onSuspendCanceled: makeEvent(),
    onUpdateAvailable: makeEvent(),
    onBrowserUpdateAvailable: makeEvent(),
    onRestartRequired: makeEvent(),
    onUserScriptMessage: makeEvent(),
    OnInstalledReason: { INSTALL: 'install', UPDATE: 'update', CHROME_UPDATE: 'chrome_update', SHARED_MODULE_UPDATE: 'shared_module_update' },
    OnRestartRequiredReason: { APP_UPDATE: 'app_update', OS_UPDATE: 'os_update', PERIODIC: 'periodic' },
    PlatformOs: { ANDROID: 'android', CROS: 'cros', LINUX: 'linux', MAC: 'mac', OPENBSD: 'openbsd', WIN: 'win' },
    PlatformArch: { ARM: 'arm', ARM64: 'arm64', X86_32: 'x86-32', X86_64: 'x86-64' },
    RequestUpdateCheckStatus: { THROTTLED: 'throttled', NO_UPDATE: 'no_update', UPDATE_AVAILABLE: 'update_available' },
    ContextType: { TAB: 'TAB', POPUP: 'POPUP', BACKGROUND: 'BACKGROUND', OFFSCREEN_DOCUMENT: 'OFFSCREEN_DOCUMENT', SIDE_PANEL: 'SIDE_PANEL' },
    connect(extensionId, connectInfo) {
      const info = connectInfo && typeof connectInfo === 'object' ? connectInfo
        : extensionId && typeof extensionId === 'object' ? extensionId : null;
      return makeDisconnectedPort((info && info.name) || '');
    },
    connectNative(application) { return makeDisconnectedPort(String(application || '')); },
    sendNativeMessage(application, message, callback) {
      if (typeof message === 'function') callback = message;
      return failApi('Native messaging host not found (not supported in the Multi Muse WebView subset)', callback);
    },
    getBackgroundPage(callback) { return finish(null, callback); },
    getContexts(filter, callback) {
      if (typeof filter === 'function') callback = filter;
      return finish([{
        contextType: IS_POPUP ? 'POPUP' : 'TAB',
        documentId: 'maam-popup',
        documentUrl: location.href,
        frameId: 0,
        tabId: 1,
        windowId: 1,
        incognito: false,
      }], callback);
    },
    getFrameId(target) { return 0; },
    setUninstallURL(url, callback) { return finish(undefined, callback); },
    requestUpdateCheck(callback) {
      if (typeof callback === 'function') {
        queueMicrotask(() => { try { callback('no_update', undefined); } catch (_) {} });
      }
      return Promise.resolve(['no_update', undefined]);
    },
    restart() { if (bridge) bridge.reloadPopup(); },
    restartAfterDelay(seconds, callback) { return finish(undefined, callback); },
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
      getBadgeBackgroundColor(details, callback) {
        if (typeof details === 'function') callback = details;
        return finish([0, 0, 0, 0], callback);
      },
      setBadgeTextColor(details, callback) { return finish(undefined, callback); },
      getBadgeTextColor(details, callback) {
        if (typeof details === 'function') callback = details;
        return finish([255, 255, 255, 255], callback);
      },
      isEnabled(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish(true, callback);
      },
      openPopup(options, callback) {
        if (typeof options === 'function') callback = options;
        return finish(undefined, callback);
      },
      getUserSettings(callback) { return finish({ isOnToolbar: true }, callback); },
      onUserSettingsChanged: makeEvent(),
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
  let registeredScripts = [];
  const shim = {
    runtime,
    storage: {
      local: makeStorageArea('local'),
      sync: makeStorageArea('sync'),
      session: makeStorageArea('session'),
      managed: makeStorageArea('managed'),
      onChanged: storageChanged,
      AccessLevel: { TRUSTED_CONTEXTS: 'TRUSTED_CONTEXTS', TRUSTED_AND_UNTRUSTED_CONTEXTS: 'TRUSTED_AND_UNTRUSTED_CONTEXTS' },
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
      detectLanguage(text, callback) {
        return finish({ isReliable: false, languages: [] }, callback);
      },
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
      captureVisibleTab(windowId, options, callback) {
        if (typeof windowId === 'function') callback = windowId;
        else if (typeof options === 'function') callback = options;
        return failApi('chrome.tabs.captureVisibleTab is not supported in the Multi Muse WebView subset', callback);
      },
      detectLanguage(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish('und', callback);
      },
      duplicate(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish(tabInfo(), callback);
      },
      getZoom(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish(1, callback);
      },
      setZoom(tabId, zoomFactor, callback) {
        if (typeof zoomFactor === 'function') callback = zoomFactor;
        return finish(undefined, callback);
      },
      getZoomSettings(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish({ mode: 'automatic', scope: 'per-origin', defaultZoomFactor: 1 }, callback);
      },
      setZoomSettings(tabId, zoomSettings, callback) {
        if (typeof zoomSettings === 'function') callback = zoomSettings;
        return finish(undefined, callback);
      },
      goBack(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return executeInTab('history.back()', callback, false).then(() => undefined);
      },
      goForward(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return executeInTab('history.forward()', callback, false).then(() => undefined);
      },
      group(options, callback) { return finish(1, callback); },
      ungroup(tabIds, callback) { return finish(undefined, callback); },
      highlight(highlightInfo, callback) {
        return finish({ id: 1, focused: true, type: 'normal', tabs: [tabInfo()] }, callback);
      },
      move(tabIds, moveProperties, callback) { return finish(tabInfo(), callback); },
      remove(tabIds, callback) { return finish(undefined, callback); },
      discard(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish(tabInfo(), callback);
      },
      TAB_ID_NONE: -1,
      onCreated: makeEvent(),
      onUpdated: makeEvent(),
      onActivated: makeEvent(),
      onRemoved: makeEvent(),
      onMoved: makeEvent(),
      onAttached: makeEvent(),
      onDetached: makeEvent(),
      onReplaced: makeEvent(),
      onZoomChange: makeEvent(),
      onHighlighted: makeEvent(),
      onSelectionChanged: makeEvent(),
      onActiveChanged: makeEvent(),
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
      registerContentScripts(scripts, callback) {
        registeredScripts = Array.isArray(scripts) ? scripts.slice() : [];
        return finish(undefined, callback);
      },
      unregisterContentScripts(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        registeredScripts = [];
        return finish(undefined, callback);
      },
      getRegisteredContentScripts(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        return finish(registeredScripts.slice(), callback);
      },
      updateContentScripts(scripts, callback) {
        registeredScripts = Array.isArray(scripts) ? scripts.slice() : registeredScripts;
        return finish(undefined, callback);
      },
      ExecutionWorld: { ISOLATED: 'ISOLATED', MAIN: 'MAIN' },
      CSSOrigin: { AUTHOR: 'AUTHOR', USER: 'USER' },
    },
    action,
    browserAction: action,
    pageAction: action,
    windows: {
      WINDOW_ID_NONE: -1,
      WINDOW_ID_CURRENT: -2,
      getCurrent(getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return finish({ id: 1, focused: true, type: 'normal', state: 'normal', tabs: [tabInfo()] }, callback);
      },
      get(windowId, getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return finish({ id: 1, focused: true, type: 'normal', state: 'normal', tabs: [tabInfo()] }, callback);
      },
      getAll(getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return finish([{ id: 1, focused: true, type: 'normal', state: 'normal', tabs: [tabInfo()] }], callback);
      },
      getLastFocused(getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return finish({ id: 1, focused: true, type: 'normal', state: 'normal', tabs: [tabInfo()] }, callback);
      },
      update(windowId, updateInfo, callback) {
        return finish({ id: 1, focused: true, type: 'normal', state: 'normal' }, callback);
      },
      remove(windowId, callback) { return finish(undefined, callback); },
      onCreated: makeEvent(),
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
      sendRequest() { return runtime.sendMessage.apply(null, arguments); },
      onRequest: runtime.onMessage,
      onRequestExternal: runtime.onMessageExternal,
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
        if (typeof details === 'function') callback = details;
        return failApi('chrome.identity is not supported in the Multi Muse WebView subset', callback);
      },
      getProfileUserInfo(callback) { return finish({ email: '', id: '' }, callback); },
      launchWebAuthFlow(details, callback) {
        return failApi('chrome.identity.launchWebAuthFlow is not supported in the Multi Muse WebView subset', callback);
      },
      onSignInChanged: makeEvent(),
    },
    // Proxy/VPN popups (Urban VPN etc.) read chrome.proxy.settings and
    // chrome.privacy before rendering; without these the popup dies or
    // spins. Values are honest: nothing here controls the real proxy.
    proxy: {
      settings: makeSetting({ mode: 'direct' }),
      onProxyError: makeEvent(),
    },
    privacy: {
      network: {
        networkPredictionEnabled: makeSetting(true),
        webRTCIPHandlingPolicy: makeSetting('default'),
        webRTCMultipleRoutesEnabled: makeSetting(true),
        webRTCNonProxiedUdpEnabled: makeSetting(true),
      },
      services: {
        alternateErrorPagesEnabled: makeSetting(true),
        autofillAddressEnabled: makeSetting(true),
        autofillCreditCardEnabled: makeSetting(true),
        passwordSavingEnabled: makeSetting(true),
        safeBrowsingEnabled: makeSetting(true),
        safeBrowsingExtendedReportingEnabled: makeSetting(false),
        searchSuggestEnabled: makeSetting(true),
        spellingServiceEnabled: makeSetting(true),
        translationServiceEnabled: makeSetting(true),
      },
      websites: {
        thirdPartyCookiesAllowed: makeSetting(true),
        hyperlinkAuditingEnabled: makeSetting(true),
        referrersEnabled: makeSetting(true),
        protectedContentEnabled: makeSetting(true),
        doNotTrackEnabled: makeSetting(false),
        topicsEnabled: makeSetting(false),
        fledgeEnabled: makeSetting(false),
        adMeasurementEnabled: makeSetting(false),
      },
    },
    webNavigation: {
      getFrame(details, callback) { return finish(null, callback); },
      getAllFrames(details, callback) {
        return finish([{ frameId: 0, parentFrameId: -1, url: tabInfo().url || '' }], callback);
      },
      onBeforeNavigate: makeEvent(),
      onCommitted: makeEvent(),
      onDOMContentLoaded: makeEvent(),
      onCompleted: makeEvent(),
      onErrorOccurred: makeEvent(),
      onCreatedNavigationTarget: makeEvent(),
      onReferenceFragmentUpdated: makeEvent(),
      onTabReplaced: makeEvent(),
      onHistoryStateUpdated: makeEvent(),
    },
    downloads: {
      download(options, callback) {
        const url = options && options.url ? String(options.url) : '';
        if (url && bridge && (url.startsWith('https://') || url.startsWith('http://'))) {
          bridge.openExternal(url);
        }
        return finish(1, callback);
      },
      search(query, callback) { return finish([], callback); },
      pause(downloadId, callback) { return finish(undefined, callback); },
      resume(downloadId, callback) { return finish(undefined, callback); },
      cancel(downloadId, callback) { return finish(undefined, callback); },
      erase(query, callback) { return finish([], callback); },
      onCreated: makeEvent(),
      onChanged: makeEvent(),
      onDeterminingFilename: makeEvent(),
    },
    history: {
      search(query, callback) { return finish([], callback); },
      getVisits(details, callback) { return finish([], callback); },
      addUrl(details, callback) { return finish(undefined, callback); },
      deleteUrl(details, callback) { return finish(undefined, callback); },
      deleteRange(range, callback) { return finish(undefined, callback); },
      deleteAll(callback) { return finish(undefined, callback); },
      onVisited: makeEvent(),
      onVisitRemoved: makeEvent(),
    },
    bookmarks: {
      getTree(callback) { return finish([], callback); },
      getChildren(id, callback) { return finish([], callback); },
      search(query, callback) { return finish([], callback); },
      getRecent(numberOfItems, callback) { return finish([], callback); },
      onCreated: makeEvent(),
      onRemoved: makeEvent(),
      onChanged: makeEvent(),
      onMoved: makeEvent(),
    },
    topSites: { get(callback) { return finish([], callback); } },
    sessions: {
      getRecentlyClosed(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        return finish([], callback);
      },
      getDevices(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        return finish([], callback);
      },
      onChanged: makeEvent(),
    },
    idle: {
      queryState(detectionIntervalInSeconds, callback) { return finish('active', callback); },
      setDetectionInterval(intervalInSeconds) {},
      onStateChanged: makeEvent(),
    },
    power: {
      requestKeepAwake(level) {},
      releaseKeepAwake() {},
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
  // Popup sizing, browser-style: Chrome grows the popup window to the
  // page (max 800x600). Here the native window is anchored top-end at
  // min(360dp, screen-24dp); report content height so it can hug the
  // page, and zoom a fixed-width body (e.g. 400px design on a 336dp
  // window) down to fit instead of clipping its right edge.
  if (IS_POPUP && typeof document !== 'undefined') {
    let appliedZoom = 1;
    let naturalWidth = 0;
    let scheduled = false;
    const reportSize = () => {
      scheduled = false;
      try {
        const body = document.body;
        const rootEl = document.documentElement;
        if (!body || !rootEl) return;
        const measured = Math.max(rootEl.scrollWidth || 0, body.scrollWidth || 0);
        // scrollWidth is in zoomed space once zoom is applied; recover
        // the natural design width before deciding the next zoom.
        naturalWidth = Math.max(naturalWidth, measured / appliedZoom);
        const available = window.innerWidth || naturalWidth;
        let zoom = 1;
        if (naturalWidth > available + 1 && available > 0) {
          zoom = Math.max(0.65, available / naturalWidth);
        }
        if (Math.abs(zoom - appliedZoom) > 0.01) {
          appliedZoom = zoom;
          body.style.zoom = zoom === 1 ? '' : String(zoom);
        }
        const rectHeight = body.getBoundingClientRect
          ? body.getBoundingClientRect().height : 0;
        const height = Math.ceil(Math.max(
          rectHeight,
          Math.max(rootEl.scrollHeight || 0, body.scrollHeight || 0) * appliedZoom,
        ));
        if (height > 0 && bridge && bridge.reportContentHeight) {
          bridge.reportContentHeight(height);
        }
      } catch (_) {}
    };
    const schedule = () => {
      if (scheduled) return;
      scheduled = true;
      if (typeof requestAnimationFrame === 'function') {
        requestAnimationFrame(reportSize);
      } else {
        setTimeout(reportSize, 50);
      }
    };
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', schedule);
    }
    window.addEventListener('load', schedule);
    window.addEventListener('resize', schedule);
    if (typeof ResizeObserver === 'function') {
      const observer = new ResizeObserver(schedule);
      const observe = () => {
        if (document.body) observer.observe(document.body);
        if (document.documentElement) observer.observe(document.documentElement);
      };
      if (document.body) observe();
      else document.addEventListener('DOMContentLoaded', observe);
    }
    // SPA popups swap spinner -> content without a resize the observer
    // always catches; a few early re-checks cover the common case.
    for (const delay of [100, 400, 1000, 2500]) setTimeout(schedule, delay);
    schedule();
  }
})();
"""
