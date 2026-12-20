package com.hendra.musemultiapp

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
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
    }

    private lateinit var geckoView: GeckoView
    private lateinit var panelRoot: FrameLayout
    private var session: GeckoSession? = null
    private var popupSession: GeckoSession? = null
    private var popupView: GeckoView? = null
    private val actions = LinkedHashMap<String, WebExtension.Action>()
    private val extensionsById = LinkedHashMap<String, WebExtension>()
    private var canGoBack = false
    private var filePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var fileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uuid = intent.getStringExtra(EXTRA_UUID) ?: "default"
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
        geckoView = GeckoView(this)
        content.addView(geckoView, FrameLayout.LayoutParams(-1, -1))
        panelRoot = FrameLayout(this).apply { visibility = View.GONE }
        content.addView(panelRoot, FrameLayout.LayoutParams(-1, -1))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        // Keep the slim toolbar below the status bar on every device.
        root.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(0, insets.systemWindowInsetTop, 0, 0)
            insets
        }

        GeckoSpike.registerPromptActivity(this)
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

    private fun showGeckoFailure(error: Throwable) {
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
            setOnClickListener { finish() }
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        }
        val puzzle = sourceButton("\uD83E\uDDE9").apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            contentDescription = "Ekstensi"
            setOnClickListener { showExtensionPanel() }
        }
        val refresh = sourceButton("Refresh").apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply {
                marginStart = dp(8)
            }
            setOnClickListener { session?.reload() }
        }
        bar.addView(back); bar.addView(spacer); bar.addView(puzzle); bar.addView(refresh)
        return bar
    }

    private fun wireSession(target: GeckoSession) {
        target.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                if (session === this@GeckoAccountActivity.session) {
                    this@GeckoAccountActivity.canGoBack = canGoBack
                }
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String,
            ): GeckoResult<GeckoSession>? {
                // OAuth/connect popups: child session in the same account
                // context so cookies land in this account's jar.
                val uuid = intent.getStringExtra(EXTRA_UUID) ?: "default"
                val child = GeckoSession(
                    GeckoSessionSettings.Builder().contextId("account-$uuid").build(),
                )
                wireSession(child)
                child.open(GeckoSpike.runtime(this@GeckoAccountActivity))
                showPopupSession(child, null) // engine loads the target URI itself
                return GeckoResult.fromValue(child)
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny>? {
                val uri = Uri.parse(request.uri)
                if (uri.scheme != "http" && uri.scheme != "https" && uri.scheme != "about") {
                    // Deep links / external schemes go to the system.
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: Throwable) {
                    }
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }
        }
        target.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                download(response)
            }

            override fun onCloseRequest(session: GeckoSession) {
                if (session === popupSession) closePopupPanel()
            }

            override fun onCrash(session: GeckoSession) {
                if (session === this@GeckoAccountActivity.session) {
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

    // ---- Extension panel (small, top-right) ----

    private fun showExtensionPanel() {
        closePopupPanel()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(listBg, borderColor, 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            elevation = dp(8).toFloat()
        }
        panel.addView(sourceText("Ekstensi", 15f, textMain, medium = true))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(
            ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(-1, -2).apply {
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

        GeckoSpike.installedExtensions(this).accept({ extensions ->
            runOnUiThread {
                list.removeAllViews()
                if (extensions.isNullOrEmpty()) {
                    list.addView(sourceText("Belum ada ekstensi terpasang.", 13f, textSub))
                }
                extensions?.forEach { extension ->
                    extensionsById[extension.id] = extension
                    attachActionDelegate(extension)
                    val name = extension.metaData.name ?: extension.id
                    val badge = actions[extension.id]?.badgeText
                    val enabled = extension.metaData.enabled
                    list.addView(sourceButton(
                        (if (badge.isNullOrBlank()) name else "$name ($badge)") +
                            if (enabled) "" else " \u00B7 nonaktif",
                    ).apply {
                        gravity = Gravity.CENTER_VERTICAL or Gravity.START
                        layoutParams = LinearLayout.LayoutParams(-1, dp(44)).apply {
                            bottomMargin = dp(6)
                        }
                        setOnClickListener {
                            val action = actions[extension.id]
                            if (action != null && enabled) {
                                closePopupPanel()
                                action.click() // triggers onTogglePopup
                            } else if (!enabled) {
                                toast("Ekstensi nonaktif. Nyalakan dari menu Saya \u2192 Ekstensi Browser.")
                            } else {
                                toast("Ekstensi ini tidak punya tombol/popup.")
                            }
                        }
                    })
                }
            }
        }, { error ->
            runOnUiThread { toast("Gagal memuat ekstensi: ${GeckoSpike.describeError(error)}") }
        })
    }

    private fun refreshExtensionDelegates() {
        GeckoSpike.installedExtensions(this).accept({ extensions ->
            extensions?.forEach { extension ->
                extensionsById[extension.id] = extension
                attachActionDelegate(extension)
            }
        }, { })
    }

    private fun attachActionDelegate(extension: WebExtension) {
        extension.setActionDelegate(object : WebExtension.ActionDelegate {
            override fun onBrowserAction(
                extension: WebExtension,
                session: GeckoSession?,
                action: WebExtension.Action,
            ) {
                actions[extension.id] = action
            }

            override fun onPageAction(
                extension: WebExtension,
                session: GeckoSession?,
                action: WebExtension.Action,
            ) {
                actions[extension.id] = action
            }

            override fun onTogglePopup(
                extension: WebExtension,
                action: WebExtension.Action,
            ): GeckoResult<GeckoSession>? = openActionPopup()

            override fun onOpenPopup(
                extension: WebExtension,
                action: WebExtension.Action,
            ): GeckoResult<GeckoSession>? = openActionPopup()
        })
        session?.webExtensionController?.setActionDelegate(extension, object : WebExtension.ActionDelegate {
            override fun onBrowserAction(
                extension: WebExtension,
                session: GeckoSession?,
                action: WebExtension.Action,
            ) {
                actions[extension.id] = action
            }
        })
    }

    private fun openActionPopup(): GeckoResult<GeckoSession> {
        val popup = GeckoSession()
        wireSession(popup)
        popup.open(GeckoSpike.runtime(this))
        runOnUiThread { showPopupSession(popup, null) }
        return GeckoResult.fromValue(popup)
    }

    private fun showPopupSession(popup: GeckoSession, uri: String?) {
        popupSession = popup
        val view = GeckoView(this)
        popupView = view
        view.setSession(popup)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(listBg, borderColor, 12)
            elevation = dp(8).toFloat()
        }
        panel.addView(sourceButton("\u2715").apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.END
            }
            setOnClickListener { closePopupPanel() }
        })
        panel.addView(view, LinearLayout.LayoutParams(-1, dp(480)))
        showPanel(panel)
        if (uri != null) popup.loadUri(uri)
    }

    private fun showPanel(panel: View) {
        panelRoot.removeAllViews()
        panelRoot.visibility = View.VISIBLE
        panelRoot.setOnClickListener { closePopupPanel() }
        val width = minOf(dp(360), resources.displayMetrics.widthPixels - dp(24))
        val params = FrameLayout.LayoutParams(width, -2).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(8)
            marginEnd = dp(12)
        }
        panel.setOnClickListener { }
        panelRoot.addView(panel, params)
    }

    private fun closePopupPanel() {
        panelRoot.removeAllViews()
        panelRoot.visibility = View.GONE
        popupSession?.close()
        popupSession = null
        popupView = null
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
            val name = extension.metaData.name ?: extension.id
            val detail = (permissions + origins + dataCollection)
                .joinToString("\n").ifBlank { "-" }
            AlertDialog.Builder(this)
                .setTitle("Pasang ekstensi?")
                .setMessage("$name\n\nIzin yang diminta:\n$detail")
                .setPositiveButton("Pasang") { _, _ -> onAllow() }
                .setNegativeButton("Batal") { _, _ -> onDeny() }
                .setOnCancelListener { onDeny() }
                .show()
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
                if (!url.startsWith("https://")) {
                    toast("URL harus https.")
                    return@setPositiveButton
                }
                closePopupPanel()
                toast("Memasang ekstensi\u2026")
                GeckoSpike.installFromUrl(this, url) { result ->
                    runOnUiThread {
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
            .setNegativeButton("Batal", null)
            .show()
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
                val name = uri.lastPathSegment ?: "extension"
                val local = File(cacheDir, "gecko-pick-${System.currentTimeMillis()}-$name")
                try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        local.outputStream().use { input.copyTo(it) }
                    } ?: throw IllegalStateException("Tidak bisa membaca file")
                } catch (t: Throwable) {
                    toast("Gagal membaca file: ${t.message}")
                    return
                }
                if (name.endsWith(".xpi", ignoreCase = true)) {
                    GeckoSpike.installSigned(this, Uri.fromFile(local).toString()).accept(
                        { ext -> runOnUiThread { toast("Terpasang: ${ext?.metaData?.name ?: ext?.id}"); refreshExtensionDelegates(); showExtensionPanel() } },
                        { error -> runOnUiThread { toast("Gagal pasang XPI: ${GeckoSpike.describeError(error)}") } },
                    )
                } else {
                    confirmUnsignedInstall(local)
                }
            }
        }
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
                    runOnUiThread {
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
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            panelRoot.visibility == View.VISIBLE -> closePopupPanel()
            canGoBack -> session?.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        GeckoSpike.permissionPrompt = null
        GeckoSpike.optionalPrompt = null
        popupSession?.close()
        session?.let {
            GeckoSpike.runtimeIfCreated()?.webExtensionController?.setTabActive(it, false)
            it.close()
        }
        super.onDestroy()
    }
}
