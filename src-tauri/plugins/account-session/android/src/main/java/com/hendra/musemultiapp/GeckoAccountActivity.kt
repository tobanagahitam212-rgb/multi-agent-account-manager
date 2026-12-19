package com.hendra.musemultiapp

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Color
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
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import org.mozilla.geckoview.WebResponse
import java.io.File

/**
 * GeckoView spike account browser. Same slim top toolbar as the WebView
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
        val uuid = intent.getStringExtra(EXTRA_UUID) ?: "spike"
        val entryUrl = intent.getStringExtra(EXTRA_ENTRY_URL)
            ?: intent.data?.getQueryParameter("url")
            ?: "https://muse.ai"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        root.addView(buildToolbar())
        val content = FrameLayout(this)
        geckoView = GeckoView(this)
        content.addView(geckoView, FrameLayout.LayoutParams(-1, -1))
        panelRoot = FrameLayout(this).apply { visibility = View.GONE }
        content.addView(panelRoot, FrameLayout.LayoutParams(-1, -1))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        GeckoSpike.permissionPrompt = { extension, permissions, origins ->
            promptInstall(extension, permissions, origins)
        }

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
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildToolbar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(Color.rgb(243, 243, 243))
        }
        val back = Button(this).apply {
            text = "←"
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { finish() }
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        }
        val puzzle = Button(this).apply {
            text = "🧩"
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { showExtensionPanel() }
        }
        val refresh = Button(this).apply {
            text = "Refresh"
            layoutParams = LinearLayout.LayoutParams(-2, dp(44))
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
                val uuid = intent.getStringExtra(EXTRA_UUID) ?: "spike"
                val child = GeckoSession(
                    GeckoSessionSettings.Builder().contextId("account-$uuid").build(),
                )
                wireSession(child)
                child.open(GeckoSpike.runtime(this@GeckoAccountActivity))
                showPopupSession(child, uri)
                return GeckoResult.fromValue(child)
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<GeckoSession.NavigationDelegate.AllowOrDeny>? {
                val uri = Uri.parse(request.uri)
                if (uri.scheme != "http" && uri.scheme != "https" && uri.scheme != "about") {
                    // Deep links / external schemes go to the system.
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: Throwable) {
                    }
                    return GeckoResult.fromValue(GeckoSession.NavigationDelegate.AllowOrDeny.DENY)
                }
                return GeckoResult.fromValue(GeckoSession.NavigationDelegate.AllowOrDeny.ALLOW)
            }
        }
        target.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                download(response)
            }

            override fun onCloseRequest(session: GeckoSession) {
                if (session === popupSession) closePopupPanel()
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
                startActivityForResult(intent, REQ_FILE_UPLOAD)
                return result
            }
        }
    }

    private fun download(response: WebResponse) {
        try {
            val request = DownloadManager.Request(Uri.parse(response.uri))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    Uri.parse(response.uri).lastPathSegment ?: "download",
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
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            elevation = dp(8).toFloat()
        }
        panel.addView(TextView(this).apply {
            text = "Ekstensi GeckoView (spike)"
            textSize = 16f
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(ScrollView(this).apply { addView(list) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        panel.addView(Button(this).apply {
            text = "Pasang XPI AMO dari URL"
            setOnClickListener { promptInstallFromUrl() }
        })
        panel.addView(Button(this).apply {
            text = "Pasang file (.xpi/.zip/.crx)"
            setOnClickListener { pickExtensionFile() }
        })
        panel.addView(Button(this).apply {
            text = "Tutup"
            setOnClickListener { closePopupPanel() }
        })
        showPanel(panel)

        GeckoSpike.installedExtensions(this).accept({ extensions ->
            runOnUiThread {
                list.removeAllViews()
                if (extensions.isNullOrEmpty()) {
                    list.addView(TextView(this).apply {
                        text = "Belum ada ekstensi terpasang."
                    })
                }
                extensions?.forEach { extension ->
                    extensionsById[extension.id] = extension
                    attachActionDelegate(extension)
                    val name = extension.metaData.name ?: extension.id
                    val badge = actions[extension.id]?.badgeText
                    list.addView(Button(this).apply {
                        text = if (badge.isNullOrBlank()) name else "$name ($badge)"
                        setOnClickListener {
                            val action = actions[extension.id]
                            if (action != null) {
                                closePopupPanel()
                                action.click() // triggers onTogglePopup
                            } else {
                                toast("Ekstensi ini tidak punya tombol/popup.")
                            }
                        }
                    })
                }
            }
        }, { error -> runOnUiThread { toast("Gagal memuat ekstensi: ${error?.message}") } })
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
            setBackgroundColor(Color.WHITE)
            elevation = dp(8).toFloat()
        }
        panel.addView(Button(this).apply {
            text = "✕"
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
    ): GeckoResult<WebExtensionController.PromptDelegate.AllowOrDeny> {
        val result = GeckoResult<WebExtensionController.PromptDelegate.AllowOrDeny>()
        runOnUiThread {
            val name = extension.metaData.name ?: extension.id
            val detail = (permissions + origins).joinToString("\n").ifBlank { "-" }
            AlertDialog.Builder(this)
                .setTitle("Pasang ekstensi?")
                .setMessage("$name\n\nIzin yang diminta:\n$detail")
                .setPositiveButton("Pasang") { _, _ ->
                    result.complete(WebExtensionController.PromptDelegate.AllowOrDeny.ALLOW)
                }
                .setNegativeButton("Batal") { _, _ ->
                    result.complete(WebExtensionController.PromptDelegate.AllowOrDeny.DENY)
                }
                .setOnCancelListener {
                    result.complete(WebExtensionController.PromptDelegate.AllowOrDeny.DENY)
                }
                .show()
        }
        return result
    }

    private fun promptInstallFromUrl() {
        val input = EditText(this).apply { hint = "https://addons.mozilla.org/.../file.xpi" }
        AlertDialog.Builder(this)
            .setTitle("Pasang XPI AMO (signed)")
            .setView(input)
            .setPositiveButton("Pasang") { _, _ ->
                val url = input.text.toString().trim()
                if (!url.startsWith("https://")) {
                    toast("URL harus https.")
                    return@setPositiveButton
                }
                GeckoSpike.installSigned(this, url).accept(
                    { ext -> runOnUiThread { toast("Terpasang: ${ext?.metaData?.name ?: ext?.id}"); refreshExtensionDelegates() } },
                    { error -> runOnUiThread { toast("Gagal pasang: ${error?.message}") } },
                )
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
                result.complete(prompt.confirm(this, *uris.toTypedArray()))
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
                        { ext -> runOnUiThread { toast("Terpasang: ${ext?.metaData?.name ?: ext?.id}"); refreshExtensionDelegates() } },
                        { error -> runOnUiThread { toast("Gagal pasang XPI: ${error?.message}") } },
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
                            },
                            onFailure = { error ->
                                toast("Gagal pasang unsigned: ${error.message}")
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
        popupSession?.close()
        session?.let {
            GeckoSpike.runtime(this).webExtensionController.setTabActive(it, false)
            it.close()
        }
        super.onDestroy()
    }
}
