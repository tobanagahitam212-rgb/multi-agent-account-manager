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
 * Enabled extensions really run: [ExtensionRuntimeManager] keeps a
 * hidden background WebView per extension (service worker / scripts /
 * page) alive while the app process lives, and popup/options/background/
 * content contexts share one native broker for runtime messages, ports,
 * storage, alarms, action state, tabs, scripting, and a CORS-bypass
 * fetch proxy. Honest limits: proxy/VPN control, declarativeNetRequest
 * enforcement, blocking webRequest, and devtools do not exist here and
 * fail Chrome-style. One banner only, and only when the background
 * actually failed to start or the popup page itself failed/timed out
 * unfinished.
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
    /** Background scripts/service worker (panel JSON or manifest). */
    val backgroundScripts: List<String> = emptyList(),
    val backgroundPage: String? = null,
    val backgroundType: String? = null,
    val backgroundPersistent: Boolean = false,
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
    // Single banner: "background" (actual start failure) or "popup"
    // (page failed / timed out unfinished); null = no banner.
    private var pageBannerKind: String? = null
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
        // Start/stop hidden backgrounds to match the enabled set;
        // deleted/disabled extensions lose their background here.
        ExtensionRuntimeManager.onBackgroundFailure = { extId, reason ->
            uiHandler.post {
                if (pageExtension?.id == extId &&
                    pageDialog?.isShowing == true
                ) {
                    showPageBanner("background", backgroundFailureText(reason))
                }
            }
        }
        ExtensionRuntimeManager.onActionChanged = {
            uiHandler.post {
                if (listDialog?.isShowing == true) renderList()
            }
        }
        ExtensionRuntimeManager.updateExtensions(
            activity, host.currentSpec()?.extensionsRoot, extensions)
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
        // Backgrounds keep running while the app process lives; only
        // detach their hidden views from this activity's decor.
        ExtensionRuntimeManager.detachBackgrounds(activity)
        ExtensionRuntimeManager.onBackgroundFailure = null
        ExtensionRuntimeManager.onActionChanged = null
    }

    /** Close just the popup/options dialog (broker closePopup). */
    fun dismissPage() {
        pageDialog?.dismiss()
    }

    /** Reload the open popup/options page (broker reloadPopup). */
    fun reloadPopupPage() {
        pageWebView?.reload()
    }

    fun openOptionsPageFor(extId: String) {
        val ext = extensions.firstOrNull { it.id == extId } ?: return
        val options = ext.optionsPath ?: return
        if (ext.enabled) openExtensionPage(ext, options, isOptions = true)
    }

    fun openExtensionPageFor(extId: String, path: String, isOptions: Boolean) {
        val ext = extensions.firstOrNull { it.id == extId } ?: return
        if (ext.enabled && path.isNotEmpty()) {
            openExtensionPage(ext, path, isOptions)
        }
    }

    private fun backgroundFailureText(reason: String): String = t(
        "Background ekstensi gagal dimulai: $reason Popup mungkin tidak berfungsi penuh; coba muat ulang.",
        "The extension background failed to start: $reason The popup may not fully work; try reloading.",
    )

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
                        (obj.optJSONArray("backgroundScripts")?.length()
                            ?: 0) > 0 ||
                        !obj.isNull("backgroundPage") ||
                        (obj.optJSONArray("warnings")?.let { arr ->
                            (0 until arr.length()).any {
                                arr.optString(it) == "background_unsupported" ||
                                arr.optString(it) == "background_runtime_subset"
                            }
                        } ?: false),
                    backgroundKind = nullableString("backgroundKind"),
                    homepageUrl = nullableString("homepageUrl"),
                    backgroundScripts = obj.optJSONArray("backgroundScripts")
                        ?.let { arr ->
                            (0 until arr.length()).map { arr.optString(it) }
                                .filter { it.isNotEmpty() }
                        } ?: emptyList(),
                    backgroundPage = nullableString("backgroundPage"),
                    backgroundType = nullableString("backgroundType"),
                    backgroundPersistent = obj.optBoolean(
                        "backgroundPersistent", false),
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
                "Ketuk ekstensi untuk membuka popup-nya. Menyalakan/mematikan memuat ulang halaman akun. Background ekstensi berjalan tersembunyi selama aplikasi hidup. Batas: proxy/VPN, declarativeNetRequest, webRequest blocking, dan devtools tidak aktif di sini.",
                "Tap an extension to open its popup. Turning one on/off reloads the account page. Extension backgrounds run hidden while the app lives. Limits: proxy/VPN, declarativeNetRequest, blocking webRequest, and devtools are not active here.",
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
        val actionTitle = ExtensionRuntimeManager
            .actionValue(ext.id, "title") as? String
        val detail = buildString {
            if (ext.version.isNotEmpty()) append("v").append(ext.version)
            if (!actionTitle.isNullOrEmpty() && actionTitle != ext.name) {
                append(" · ").append(actionTitle)
            }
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
        val badgeText = ExtensionRuntimeManager
            .actionValue(ext.id, "badgeText") as? String
        if (ext.enabled && !badgeText.isNullOrEmpty()) {
            row.addView(TextView(activity).apply {
                text = badgeText.take(8)
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#DC2626"))
                    cornerRadius = dp(8).toFloat()
                }
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(4) }
            })
        }
        val toggle = Switch(activity).apply {
            minHeight = dp(44)
            minimumHeight = dp(44)
            isChecked = ext.enabled
            contentDescription = t("Aktifkan ${ext.name}", "Enable ${ext.name}")
            setOnCheckedChangeListener { _, checked ->
                if (checked != ext.enabled) {
                    ext.enabled = checked
                    // Stop/start the hidden background immediately;
                    // the Rust round-trip then reloads the page.
                    ExtensionRuntimeManager.onExtensionToggled(
                        activity, host.currentSpec()?.extensionsRoot,
                        ext, checked)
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
        if (ext.hasBackground) {
            val failure = ExtensionRuntimeManager.backgroundFailure(ext.id)
            lines.add(
                when {
                    !ext.enabled -> t(
                        "Background ekstensi akan berjalan tersembunyi selama aplikasi hidup setelah diaktifkan.",
                        "The extension background will run hidden while the app lives once enabled.",
                    )
                    failure != null -> backgroundFailureText(failure)
                    else -> t(
                        "Background ekstensi berjalan tersembunyi selama aplikasi hidup; popup, background, dan content script saling terhubung.",
                        "The extension background runs hidden while the app lives; popup, background, and content scripts are connected.",
                    )
                },
            )
        }
        lines.add(
            t(
                "Batas di browser ini: proxy/VPN, declarativeNetRequest, webRequest blocking, dan devtools tidak aktif.",
                "Limits in this browser: proxy/VPN, declarativeNetRequest, blocking webRequest, and devtools are not active.",
            ),
        )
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
                ExtensionRuntimeManager.onExtensionToggled(
                    activity, host.currentSpec()?.extensionsRoot, ext, true)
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
        pageBannerKind = null
        // Make sure the hidden background is running before the popup
        // starts messaging it.
        ExtensionRuntimeManager.ensureBackground(activity, ext, force = false)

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

        // Single banner, shown only on an actual background start
        // failure or a popup page failure/unfinished timeout (see
        // showPageBanner). No preemptive background warning: the
        // background really runs now.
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
            ExtensionRuntimeManager.registerPageContext(
                this, ext, if (isOptions) "options" else "popup",
                PopupHostActions(ext, this))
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
        ExtensionRuntimeManager.backgroundFailure(ext.id)?.let { reason ->
            showPageBanner("background", backgroundFailureText(reason))
        }
        schedulePageTimeout(ext)
        webView.loadUrl("https://${ExtensionFiles.HOST}/${ext.id}/$encodedPath")
    }

    /**
     * The single amber banner with fallbacks: options page, extension
     * homepage, reload. Shown only for an actual background failure
     * or a popup page failure/unfinished timeout.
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

    private fun showPageBanner(kind: String, message: String) {
        // One banner only: a background failure outranks a popup
        // timeout, and neither duplicates.
        if (pageBannerKind == "background" && kind != "background") return
        pageBannerKind = kind
        pageTimeoutText?.text = message
        pageTimeoutBar?.visibility = View.VISIBLE
    }

    private fun hidePageBanner(kind: String) {
        if (pageBannerKind != kind) return
        pageBannerKind = null
        pageTimeoutBar?.visibility = View.GONE
    }

    private fun reloadPage() {
        val ext = pageExtension ?: return
        pageFinished = false
        hidePageBanner("popup")
        // Reloading after a background failure retries the background.
        if (ExtensionRuntimeManager.backgroundFailure(ext.id) != null) {
            hidePageBanner("background")
            ExtensionRuntimeManager.restartBackground(activity, ext)
        }
        pageProgress?.visibility = View.VISIBLE
        schedulePageTimeout(ext)
        pageWebView?.reload()
    }

    private fun cancelPageTimeout() {
        pageTimeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        pageTimeoutRunnable = null
    }

    /**
     * If the popup page itself still has not finished loading after
     * the timeout, surface reload + fallbacks instead of an endless
     * spinner. A finished page never gets a timeout banner, even if
     * the app inside is still working.
     */
    private fun schedulePageTimeout(ext: PanelExtension) {
        cancelPageTimeout()
        val runnable = Runnable {
            if (pageDialog?.isShowing != true || pageExtension !== ext) {
                return@Runnable
            }
            pageProgress?.visibility = View.GONE
            if (pageFinished) return@Runnable
            showPageBanner(
                "popup",
                t(
                    "Popup belum selesai dimuat setelah ${POPUP_LOAD_TIMEOUT_MS / 1000} detik.",
                    "The popup has not finished loading after ${POPUP_LOAD_TIMEOUT_MS / 1000} seconds.",
                ),
            )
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
        pageBannerKind = null
        val webView = pageWebView ?: return
        pageWebView = null
        pageExtension = null
        // Drop the popup/options context and its ports; the hidden
        // background keeps running.
        ExtensionRuntimeManager.unregisterWebView(webView)
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface("__maamExtNative")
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
                hidePageBanner("popup")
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
                showPageBanner(
                    "popup",
                    t(
                        "Popup gagal dimuat (${error.description}). Coba muat ulang.",
                        "The popup failed to load (${error.description}). Try reloading.",
                    ),
                )
            }
        }

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val url = request.url ?: return true
            if (url.host == ExtensionFiles.HOST) return false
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
            if (url.host != ExtensionFiles.HOST) return null
            return ExtensionFiles.serve(extensionsRoot, ext, url) { html ->
                injectShim(html, ext, isOptions)
            }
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
                        if (request.url?.host != ExtensionFiles.HOST) {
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
     * Host actions for the broker on behalf of this popup/options
     * page. The page itself only sees `__maamExtNative.post`; these
     * run on the native side of the envelope protocol.
     */
    private inner class PopupHostActions(
        private val ext: PanelExtension,
        private val webView: WebView,
    ) : ExtensionHostActions {
        override fun tabInfoJson(): String = host.accountTabInfoJson()

        override fun evalInAccountPage(
            script: String,
            callback: (String?) -> Unit,
        ) {
            host.evalInAccountPage(script, callback)
        }

        override fun openExternalUrl(url: String) {
            if (url.startsWith("https://") || url.startsWith("http://") ||
                url.startsWith("mailto:") || url.startsWith("tel:")
            ) {
                uiHandler.post { host.openExternalUrl(url) }
            }
        }

        override fun openOptionsPage(extId: String) {
            uiHandler.post { openOptionsPageFor(extId) }
        }

        override fun openExtensionPage(
            extId: String,
            path: String,
            isOptions: Boolean,
        ) {
            uiHandler.post { openExtensionPageFor(extId, path, isOptions) }
        }

        override fun closePopup() {
            uiHandler.post { pageDialog?.dismiss() }
        }

        override fun reportContentHeight(cssPx: Int) {
            uiHandler.post {
                if (pageWebView === webView) onPopupContentHeight(cssPx)
            }
        }

        override fun reloadPopup() {
            uiHandler.post { webView.reload() }
        }

        override fun showNotification(title: String, message: String) {
            uiHandler.post {
                Toast.makeText(
                    activity,
                    if (message.isEmpty()) title else "$title\n$message",
                    Toast.LENGTH_LONG,
                ).show()
            }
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
        }) + fitStyle + "<script>" + ExtensionShim.build(ext, if (isOptions) "options" else "popup") + "</script>"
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

    companion object {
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
