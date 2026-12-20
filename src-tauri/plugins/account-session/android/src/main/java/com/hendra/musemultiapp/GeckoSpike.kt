package com.hendra.musemultiapp

import com.hendra.musemultiapp.session.BuildConfig

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * GeckoView runtime for the main APK's account browser (arm64).
 */
object GeckoSpike {
    private const val TAG = "GeckoSpike"
    const val GECKOVIEW_VERSION = "162.0.20261214154921"

    @Volatile
    private var runtime: GeckoRuntime? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * GeckoView controller/pref calls (webExtensionController.install,
     * GeckoPreferenceController.setGeckoPref, list/enable/uninstall,
     * installBuiltIn) require the UI thread: they post to a Handler
     * bound to the calling thread's Looper, so calling them from a
     * bare Thread {} (no Looper) fails/hangs. That made every
     * install-from-URL and Chrome-converted install fail in practice,
     * because download/conversion run on a worker thread. All such
     * calls go through here; results still arrive via callback.
     */
    internal fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun enabled(context: Context): Boolean {
        if (!BuildConfig.GECKO_ENABLED) return false
        val prefs = context.getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
        return prefs.getBoolean("enabled", true)
    }

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", value).apply()
    }

    fun runtimeIfCreated(): GeckoRuntime? = runtime

    @Synchronized
    fun runtime(context: Context): GeckoRuntime {
        runtime?.let { return it }
        val created = GeckoRuntime.create(context.applicationContext)
        created.webExtensionController.setPromptDelegate(PromptDelegate(context.applicationContext))
        runtime = created
        // Startup reset: if a previous process died while the unsigned
        // install pref was flipped, restore signature checking now.
        val prefs = context.applicationContext
            .getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
        if (prefs.getBoolean("signatures_pref_touched", false)) {
            prefs.edit().putBoolean("signatures_pref_touched", false).apply()
            restoreSignaturePref()
        }
        // No account browser is open yet in this process: a proxy pref
        // left by a previous process must not route this session.
        clearAccountProxy()
        return created
    }

    /**
     * Permission prompts: ask the user through the activity callbacks.
     * GeckoView 162 PromptDelegate passes three arrays (permissions,
     * origins, data-collection permissions); install prompts answer
     * with PermissionPromptResponse, optional/update with AllowOrDeny
     * (top-level org.mozilla.geckoview.AllowOrDeny in 162).
     */
    var permissionPrompt: ((
        WebExtension, Array<String>, Array<String>, Array<String>,
    ) -> GeckoResult<WebExtension.PermissionPromptResponse>)? = null

    var optionalPrompt: ((
        WebExtension, Array<String>, Array<String>, Array<String>,
    ) -> GeckoResult<AllowOrDeny>)? = null

    /** Foreground activity that can show the install permission dialog
     * when install starts from the manager (Me) page instead of the
     * account browser. Registered by the plugin and Gecko activity. */
    @Volatile
    var promptActivity: WeakReference<Activity>? = null

    fun registerPromptActivity(activity: Activity) {
        promptActivity = WeakReference(activity)
    }

    /** Live Gecko account browser, so an OAuth deep-link callback can
     * return to the originating account instead of the main menu. */
    @Volatile
    var accountActivity: WeakReference<GeckoAccountActivity>? = null

    fun registerAccountActivity(activity: GeckoAccountActivity) {
        accountActivity = WeakReference(activity)
    }

    fun unregisterAccountActivity(activity: GeckoAccountActivity) {
        if (accountActivity?.get() === activity) accountActivity = null
        if (promptActivity?.get() === activity) promptActivity = null
    }

    fun bringAccountBrowserToFront(context: Context): Boolean {
        val activity = accountActivity?.get() ?: return false
        if (activity.isFinishing || activity.isDestroyed) return false
        return runCatching {
            context.startActivity(
                android.content.Intent(context, GeckoAccountActivity::class.java).apply {
                    addFlags(
                        android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                },
            )
            activity.onOAuthCallbackReturn()
            true
        }.getOrDefault(false)
    }

    /** Real failure cause, never "null": Gecko install exceptions carry
     * an error code, other throwables their class and message chain. */
    fun describeError(error: Throwable?): String {
        if (error == null) return "GeckoView menolak instalasi tanpa rincian error"
        if (error is WebExtension.InstallException) {
            return "Instalasi ditolak GeckoView (code=${error.code})" +
                (error.message?.let { ": $it" } ?: "")
        }
        val parts = mutableListOf<String>()
        var current: Throwable? = error
        while (current != null && parts.size < 3) {
            val message = current.message?.takeIf { it.isNotBlank() }
            parts += if (message != null) "${current.javaClass.simpleName}: $message"
            else current.javaClass.simpleName
            current = current.cause
        }
        return parts.joinToString(" <- ")
    }

    private fun defaultPrompt(
        extension: WebExtension,
        permissions: Array<out String>,
        origins: Array<out String>,
        dataCollection: Array<out String>,
        onAllow: () -> Unit,
        onDeny: () -> Unit,
    ): Boolean {
        val activity = promptActivity?.get() ?: return false
        if (activity.isFinishing || activity.isDestroyed) return false
        activity.runOnUiThread {
            val name = extension.metaData.name ?: extension.id
            val detail: String = (permissions.asList() + origins.asList() + dataCollection.asList())
                .joinToString("\n").ifBlank { "-" }
            AlertDialog.Builder(activity)
                .setTitle("Pasang ekstensi?")
                .setMessage("$name\n\nIzin yang diminta:\n$detail")
                .setPositiveButton("Pasang") { _, _ -> onAllow() }
                .setNegativeButton("Batal") { _, _ -> onDeny() }
                .setOnCancelListener { onDeny() }
                .show()
        }
        return true
    }

    private class PromptDelegate(private val appContext: Context) :
        WebExtensionController.PromptDelegate {
        override fun onInstallPromptRequest(
            extension: WebExtension,
            permissions: Array<out String>,
            origins: Array<out String>,
            dataCollectionPermissions: Array<out String>,
        ): GeckoResult<WebExtension.PermissionPromptResponse> {
            val prompt = permissionPrompt
            return if (prompt != null) {
                @Suppress("UNCHECKED_CAST")
                prompt(
                    extension,
                    permissions as Array<String>,
                    origins as Array<String>,
                    dataCollectionPermissions as Array<String>,
                )
            } else {
                val result = GeckoResult<WebExtension.PermissionPromptResponse>()
                val shown = defaultPrompt(
                    extension, permissions, origins, dataCollectionPermissions,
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
                if (!shown) {
                    // No UI attached: deny rather than silently install.
                    result.complete(
                        WebExtension.PermissionPromptResponse(false, false, false),
                    )
                }
                result
            }
        }

        override fun onOptionalPrompt(
            extension: WebExtension,
            permissions: Array<out String>,
            origins: Array<out String>,
            dataCollectionPermissions: Array<out String>,
        ): GeckoResult<AllowOrDeny> = askOptional(
            extension, permissions, origins, dataCollectionPermissions,
        )

        override fun onUpdatePrompt(
            extension: WebExtension,
            newPermissions: Array<out String>,
            newOrigins: Array<out String>,
            newDataCollectionPermissions: Array<out String>,
        ): GeckoResult<AllowOrDeny> = askOptional(
            extension, newPermissions, newOrigins, newDataCollectionPermissions,
        )

        private fun askOptional(
            extension: WebExtension,
            permissions: Array<out String>,
            origins: Array<out String>,
            dataCollectionPermissions: Array<out String>,
        ): GeckoResult<AllowOrDeny> {
            val prompt = optionalPrompt
            return if (prompt != null) {
                @Suppress("UNCHECKED_CAST")
                prompt(
                    extension,
                    permissions as Array<String>,
                    origins as Array<String>,
                    dataCollectionPermissions as Array<String>,
                )
            } else {
                val result = GeckoResult<AllowOrDeny>()
                val shown = defaultPrompt(
                    extension, permissions, origins, dataCollectionPermissions,
                    onAllow = { result.complete(AllowOrDeny.ALLOW) },
                    onDeny = { result.complete(AllowOrDeny.DENY) },
                )
                if (!shown) result.complete(AllowOrDeny.DENY)
                result
            }
        }
    }

    /**
     * Install a signed AMO XPI from an https URL or a local file Uri.
     * Signature validation is Gecko's; the permission prompt delegate above
     * gates the install on explicit user approval in the activity.
     */
    fun installSigned(context: Context, uri: String): GeckoResult<WebExtension> {
        // Callers include the download worker thread in
        // installFromUrl: controller.install must run on main.
        val result = GeckoResult<WebExtension>()
        runOnMain {
            try {
                runtime(context).webExtensionController.install(
                    uri,
                    WebExtensionController.INSTALLATION_METHOD_FROM_FILE,
                ).accept(
                    { ext ->
                        if (ext != null) result.complete(ext)
                        else result.completeExceptionally(
                            IllegalStateException(
                                "Install returned no extension",
                            ),
                        )
                    },
                    { error ->
                        result.completeExceptionally(
                            error ?: IllegalStateException(
                                "XPI install failed",
                            ),
                        )
                    },
                )
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            }
        }
        return result
    }

    /**
     * Convert a Chrome .zip/.crx into an unsigned XPI and install it.
     * Requires explicit user consent (caller shows the warning dialog first).
     * Sets xpinstall.signatures.required=false for the install, then restores
     * it. On release-channel GeckoView this pref may be ignored
     * (MOZ_REQUIRE_SIGNING); the install result then fails and the caller
     * must surface that failure honestly.
     */
    fun installChromeConverted(
        context: Context,
        source: File,
        onDone: (Result<WebExtension>) -> Unit,
    ) {
        Thread {
            try {
                // Conversion (zip work) stays on the worker thread;
                // everything GeckoView (pref + install) is posted to
                // main below — this thread has no Looper.
                val xpi = ChromeToXpiConverter.convert(context, source)
                context.applicationContext
                    .getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
                    .edit().putBoolean("signatures_pref_touched", true).apply()
                runOnMain {
                GeckoPreferenceController.setGeckoPref(
                    "xpinstall.signatures.required", false,
                    GeckoPreferenceController.PREF_BRANCH_USER,
                )
                    .accept(
                        {
                            runtime(context).webExtensionController.install(
                                Uri.fromFile(xpi).toString(),
                                WebExtensionController.INSTALLATION_METHOD_FROM_FILE,
                            ).accept(
                                { ext ->
                                    xpi.delete()
                                    restoreSignaturePref()
                                    if (ext != null) {
                                        val conversion =
                                            ChromeToXpiConverter.lastConversion
                                        recordManifestPaths(
                                            context, ext.id,
                                            conversion?.popupPath,
                                            conversion?.optionsPath,
                                            conversion?.notes ?: emptyList(),
                                        )
                                        onDone(Result.success(ext))
                                    } else onDone(Result.failure(IllegalStateException("Install returned no extension")))
                                },
                                { error ->
                                    xpi.delete()
                                    restoreSignaturePref()
                                    onDone(Result.failure(error ?: IllegalStateException("Unsigned install failed")))
                                },
                            )
                        },
                        { error ->
                            xpi.delete()
                            restoreSignaturePref()
                            onDone(Result.failure(error ?: IllegalStateException("Could not set unsigned pref")))
                        },
                    )
                }
            } catch (t: Throwable) {
                onDone(Result.failure(t))
            }
        }.start()
    }

    private fun restoreSignaturePref() {
        // Restore the original (default) value: signature checking ON.
        // GeckoView exposes no about:config, so the pref can only have
        // been flipped by our own unsigned-install path; the touched
        // flag above lets startup repair a crash mid-install.
        runOnMain {
            try {
                GeckoPreferenceController.setGeckoPref(
                    "xpinstall.signatures.required", true,
                    GeckoPreferenceController.PREF_BRANCH_USER,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "restore signature pref failed", t)
            }
        }
    }

    // ---- Per-account proxy (Gecko prefs, runtime-global) ----
    // GeckoView has no per-session proxy API; prefs are the supported
    // route. Only one account browser is foreground at a time, so the
    // account activity applies its proxy on open and clears it on
    // destroy. The resolved proxy is normally a local http bridge
    // without auth; userinfo, when present, is not sent (Firefox
    // would prompt) and is reported to the caller.
    fun applyAccountProxy(proxyUrl: String?): Boolean {
        val cleaned = proxyUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) {
            clearAccountProxy()
            return true
        }
        val uri = runCatching { Uri.parse(cleaned) }.getOrNull() ?: return false
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
        val scheme = uri.scheme?.lowercase() ?: "http"
        val port = if (uri.port > 0) uri.port else when (scheme) {
            "https" -> 443
            "socks5", "socks5h", "socks" -> 1080
            else -> 8080
        }
        fun pref(name: String, value: Any) {
            // setGeckoPref only has String/Int/Boolean overloads, so
            // dispatch on the concrete type instead of passing Any.
            // Posted to main (FIFO, so pref order is preserved).
            runOnMain {
            runCatching {
                when (value) {
                    is String -> GeckoPreferenceController.setGeckoPref(
                        name, value, GeckoPreferenceController.PREF_BRANCH_USER,
                    )
                    is Int -> GeckoPreferenceController.setGeckoPref(
                        name, value, GeckoPreferenceController.PREF_BRANCH_USER,
                    )
                    is Boolean -> GeckoPreferenceController.setGeckoPref(
                        name, value, GeckoPreferenceController.PREF_BRANCH_USER,
                    )
                    else -> throw IllegalArgumentException(
                        "Unsupported pref type: ${value.javaClass.simpleName}",
                    )
                }
            }
            }
        }
        pref("network.proxy.no_proxies_on", "localhost, 127.0.0.1")
        if (scheme.startsWith("socks")) {
            pref("network.proxy.socks", host)
            pref("network.proxy.socks_port", port)
            pref("network.proxy.socks_version", 5)
            pref("network.proxy.socks_remote_dns", true)
            pref("network.proxy.http", "")
            pref("network.proxy.ssl", "")
        } else {
            pref("network.proxy.http", host)
            pref("network.proxy.http_port", port)
            pref("network.proxy.ssl", host)
            pref("network.proxy.ssl_port", port)
            pref("network.proxy.share_proxy_settings", true)
            pref("network.proxy.socks", "")
        }
        pref("network.proxy.type", 1)
        return uri.userInfo.isNullOrBlank()
    }

    fun clearAccountProxy() {
        runOnMain {
        runCatching {
            GeckoPreferenceController.setGeckoPref(
                "network.proxy.type", 0,
                GeckoPreferenceController.PREF_BRANCH_USER,
            )
        }
        }
    }

    /**
     * Install any supported package file into the same GeckoView runtime
     * the account browser reads: signed .xpi directly, Chrome .zip/.crx
     * converted to unsigned XPI (caller obtained consent). This is the
     * single extension system shared by the Me dialog and the puzzle
     * panel, so an extension installed in Me appears in the browser.
     */
    fun installFromFile(
        context: Context,
        source: File,
        onDone: (Result<WebExtension>) -> Unit,
    ) {
        if (source.name.endsWith(".xpi", ignoreCase = true)) {
            // Capture manifest popup/options before install: GeckoView
            // never reports the popup path back to us.
            val manifestPaths = ChromeToXpiConverter.manifestPaths(source)
            installSigned(context, Uri.fromFile(source).toString()).accept(
                { ext ->
                    if (ext != null) {
                        recordManifestPaths(
                            context, ext.id,
                            manifestPaths.first, manifestPaths.second,
                        )
                        onDone(Result.success(ext))
                    } else onDone(Result.failure(IllegalStateException("Install returned no extension")))
                },
                { error -> onDone(Result.failure(error ?: IllegalStateException("XPI install failed"))) },
            )
        } else {
            installChromeConverted(context, source, onDone)
        }
    }

    /**
     * Install from a URL the user pasted: AMO add-on page (resolved via
     * the public AMO API to the latest signed XPI), direct https .xpi,
     * or direct https .zip/.crx (downloaded, then converted). Chrome Web
     * Store URLs are resolved by the Rust side before reaching here.
     */
    fun installFromUrl(
        context: Context,
        url: String,
        onDone: (Result<WebExtension>) -> Unit,
    ) {
        Thread {
            try {
                val amoSlug = amoSlugFromUrl(url)
                val chromeId = chromeWebStoreIdFromUrl(url)
                when {
                    chromeId != null -> {
                        // Same resolver as the Me dialog (Rust
                        // web_store_crx_url): Google's official update
                        // endpoint serves the signed .crx for the id.
                        val crxUrl = "https://clients2.google.com/service/update2/crx" +
                            "?response=redirect&prodversion=144.0.0.0" +
                            "&acceptformat=crx2,crx3&x=id%3D" + chromeId +
                            "%26installsource%3Dondemand%26uc"
                        val file = downloadToCache(context, crxUrl, "$chromeId.crx")
                        installFromFile(context, file) { result ->
                            file.delete()
                            onDone(result)
                        }
                    }
                    amoSlug != null -> {
                        val xpiUrl = resolveAmoXpiUrl(amoSlug)
                        installSigned(context, xpiUrl).accept(
                            { ext ->
                                if (ext != null) onDone(Result.success(ext))
                                else onDone(Result.failure(IllegalStateException("Install returned no extension")))
                            },
                            { error -> onDone(Result.failure(error ?: IllegalStateException("AMO install failed"))) },
                        )
                    }
                    url.substringBefore('?').endsWith(".xpi", ignoreCase = true) -> {
                        installSigned(context, url).accept(
                            { ext ->
                                if (ext != null) onDone(Result.success(ext))
                                else onDone(Result.failure(IllegalStateException("Install returned no extension")))
                            },
                            { error -> onDone(Result.failure(error ?: IllegalStateException("XPI install failed"))) },
                        )
                    }
                    else -> {
                        val file = downloadToCache(context, url)
                        installFromFile(context, file) { result ->
                            file.delete()
                            onDone(result)
                        }
                    }
                }
            } catch (t: Throwable) {
                onDone(Result.failure(t))
            }
        }.start()
    }

    /** Chrome Web Store page URL or bare 32-char extension id. */
    fun chromeWebStoreIdFromUrl(url: String): String? {
        val trimmed = url.trim()
        if (Regex("^[a-p]{32}$").matches(trimmed)) return trimmed
        val uri = try { Uri.parse(trimmed) } catch (_: Throwable) { return null }
        val host = uri.host?.lowercase() ?: return null
        if (host != "chromewebstore.google.com" && host != "chrome.google.com") {
            return null
        }
        return uri.pathSegments?.lastOrNull()
            ?.takeIf { Regex("^[a-p]{32}$").matches(it) }
    }

    fun amoSlugFromUrl(url: String): String? {
        val uri = try { Uri.parse(url) } catch (_: Throwable) { return null }
        if (uri.host != "addons.mozilla.org") return null
        val segments = uri.pathSegments ?: return null
        val addonIndex = segments.indexOf("addon")
        if (addonIndex < 0 || addonIndex + 1 >= segments.size) return null
        return segments[addonIndex + 1].takeIf { it.isNotBlank() }
    }

    private fun resolveAmoXpiUrl(slug: String): String {
        val api = "https://addons.mozilla.org/api/v5/addons/addon/$slug/"
        val body = httpGetText(api)
            ?: throw IllegalStateException("Add-on AMO tidak ditemukan: $slug")
        val file = JSONObject(body)
            .optJSONObject("current_version")
            ?.optJSONObject("file")
            ?: throw IllegalStateException("AMO tidak menyediakan file XPI untuk $slug")
        val xpiUrl = file.optString("url")
        if (!xpiUrl.startsWith("https://")) {
            throw IllegalStateException("AMO mengembalikan URL XPI tidak valid untuk $slug")
        }
        return xpiUrl
    }

    private fun httpGetText(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.setRequestProperty("Accept", "application/json")
        return try {
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadToCache(
        context: Context,
        url: String,
        forcedName: String? = null,
    ): File {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 60000
        connection.instanceFollowRedirects = true
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Unduhan gagal: HTTP ${connection.responseCode}")
            }
            val name = forcedName ?: Uri.parse(url).lastPathSegment
                ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                ?.takeIf { it.contains('.') } ?: "extension.zip"
            val out = File(
                File(context.cacheDir, "gecko-spike").apply { mkdirs() },
                "download-${System.currentTimeMillis()}-$name",
            )
            // Cap enforced DURING the copy, not after: a hostile or
            // broken server must not fill the disk first.
            val maxBytes = 50L * 1024 * 1024
            try {
                connection.inputStream.use { input ->
                    out.outputStream().use { output ->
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
                }
            } catch (t: Throwable) {
                out.delete()
                throw t
            }
            if (out.length() == 0L) {
                out.delete()
                throw IllegalStateException("Unduhan kosong")
            }
            return out
        } finally {
            connection.disconnect()
        }
    }

    // ---- Action / popup registry ---------------------------------------
    // GeckoView exposes no popup path (MetaData has baseUrl +
    // optionsPageUrl only, Action has title/badge/icon only), so the
    // popup path used to be hardcoded null in the Me list. It is now
    // recorded from every truthful source: the manifest at install
    // time (Chrome conversion / local XPI) and the moz-extension URL
    // the popup session actually loads. Persisted per extension id so
    // it survives process death; forgotten on uninstall.
    data class ActionInfo(
        val title: String? = null,
        val badgeText: String? = null,
        val hasPopup: Boolean = false,
        val popupPath: String? = null,
        val optionsPath: String? = null,
        val conversionNotes: List<String> = emptyList(),
    )

    private val actionInfoById = ConcurrentHashMap<String, ActionInfo>()

    fun actionInfo(id: String): ActionInfo? = actionInfoById[id]

    fun recordAction(id: String, title: String?, badgeText: String?) {
        actionInfoById.compute(id) { _, old ->
            (old ?: ActionInfo()).copy(
                title = title ?: old?.title,
                badgeText = badgeText,
            )
        }
    }

    fun recordPopupOpened(context: Context, id: String, popupPath: String?) {
        val clean = popupPath?.trim()?.trimStart('/')?.takeIf { it.isNotBlank() }
        actionInfoById.compute(id) { _, old ->
            (old ?: ActionInfo()).copy(
                hasPopup = true,
                popupPath = clean ?: old?.popupPath,
            )
        }
        if (clean != null) {
            context.applicationContext
                .getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
                .edit().putString("popup_path:$id", clean).apply()
        }
    }

    /** Manifest-declared popup/options paths captured at install time. */
    fun recordManifestPaths(
        context: Context,
        id: String,
        popupPath: String?,
        optionsPath: String?,
        conversionNotes: List<String> = emptyList(),
    ) {
        val cleanPopup = popupPath?.trim()?.trimStart('/')
            ?.takeIf { it.isNotBlank() }
        val cleanOptions = optionsPath?.trim()?.trimStart('/')
            ?.takeIf { it.isNotBlank() }
        actionInfoById.compute(id) { _, old ->
            (old ?: ActionInfo()).copy(
                hasPopup = old?.hasPopup == true || cleanPopup != null,
                popupPath = cleanPopup ?: old?.popupPath,
                optionsPath = cleanOptions ?: old?.optionsPath,
                conversionNotes = conversionNotes.ifEmpty {
                    old?.conversionNotes ?: emptyList()
                },
            )
        }
        val prefs = context.applicationContext
            .getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (cleanPopup != null) editor.putString("popup_path:$id", cleanPopup)
        if (cleanOptions != null) {
            editor.putString("options_path:$id", cleanOptions)
        }
        editor.apply()
    }

    fun popupPathFor(context: Context, id: String): String? =
        actionInfoById[id]?.popupPath ?: context.applicationContext
            .getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
            .getString("popup_path:$id", null)?.takeIf { it.isNotBlank() }

    fun optionsPathFor(context: Context, id: String): String? =
        actionInfoById[id]?.optionsPath ?: context.applicationContext
            .getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
            .getString("options_path:$id", null)?.takeIf { it.isNotBlank() }

    fun hasPopup(context: Context, id: String): Boolean =
        actionInfoById[id]?.hasPopup == true || popupPathFor(context, id) != null

    /** Disable: the action is gone, manifest facts stay. */
    fun forgetAction(id: String) {
        actionInfoById.computeIfPresent(id) { _, old ->
            old.copy(title = null, badgeText = null, hasPopup = false)
        }
    }

    /** Uninstall: nothing about the extension may linger. */
    fun forgetExtension(context: Context, id: String) {
        actionInfoById.remove(id)
        context.applicationContext
            .getSharedPreferences("gecko_spike", Context.MODE_PRIVATE)
            .edit()
            .remove("popup_path:$id")
            .remove("options_path:$id")
            .apply()
    }

    fun setEnabled(
        context: Context,
        id: String,
        enabled: Boolean,
        onDone: (Result<WebExtension>) -> Unit,
    ) {
        runOnMain {
        installedExtensions(context).accept({ extensions ->
            val extension = extensions?.firstOrNull { it.id == id }
            if (extension == null) {
                onDone(Result.failure(IllegalStateException("Ekstensi tidak ditemukan: $id")))
                return@accept
            }
            val controller = runtime(context).webExtensionController
            val result = if (enabled) {
                controller.enable(extension, WebExtensionController.EnableSource.USER)
            } else {
                controller.disable(extension, WebExtensionController.EnableSource.USER)
            }
            result.accept(
                { ext ->
                    if (ext != null) {
                        if (!enabled) forgetAction(id)
                        onDone(Result.success(ext))
                    } else onDone(Result.failure(IllegalStateException("GeckoView tidak mengembalikan ekstensi")))
                },
                { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal mengubah status ekstensi"))) },
            )
        }, { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal memuat ekstensi"))) })
        }
    }

    fun uninstall(
        context: Context,
        id: String,
        onDone: (Result<Unit>) -> Unit,
    ) {
        runOnMain {
        installedExtensions(context).accept({ extensions ->
            val extension = extensions?.firstOrNull { it.id == id }
            if (extension == null) {
                onDone(Result.failure(IllegalStateException("Ekstensi tidak ditemukan: $id")))
                return@accept
            }
            runtime(context).webExtensionController.uninstall(extension).accept(
                {
                    forgetExtension(context, id)
                    onDone(Result.success(Unit))
                },
                { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal menghapus ekstensi"))) },
            )
        }, { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal memuat ekstensi"))) })
        }
    }

    const val CONNECTOR_BRIDGE_ID = "connector-bridge@multi-muse"
    const val FAKE_LOCATION_ID = "fake-location@multi-muse"

    /** User extensions only; the built-in connector bridge is ours. */
    fun installedExtensions(context: Context): GeckoResult<List<WebExtension>> {
        val result = GeckoResult<List<WebExtension>>()
        runOnMain {
        try {
        runtime(context).webExtensionController.list().accept(
            { extensions ->
                val userExtensions = extensions.orEmpty().filter {
                    it.id != CONNECTOR_BRIDGE_ID && it.id != FAKE_LOCATION_ID
                }
                // Prune action state for extensions that no longer
                // exist (uninstalled elsewhere); a stale action must
                // never be clicked or shown again.
                val liveIds = userExtensions.map { it.id }.toSet()
                actionInfoById.keys.retainAll(liveIds)
                result.complete(userExtensions)
            },
            { error ->
                result.completeExceptionally(
                    error ?: IllegalStateException("Gagal memuat ekstensi"),
                )
            },
        )
        } catch (t: Throwable) {
            result.completeExceptionally(t)
        }
        }
        return result
    }

    // ---- Built-in connector bridge -------------------------------------
    // Content script on Meta pages detects Connect clicks and answers
    // connector-status probes from the account's own session; messages
    // arrive here through the native-messaging port ("browser").
    @Volatile
    var bridgePort: WebExtension.Port? = null
    @Volatile
    var bridgeMessageHandler: ((String) -> Unit)? = null
    @Volatile
    private var bridgeInstallStarted = false

    @Synchronized
    fun ensureConnectorBridge(context: Context) {
        if (bridgeInstallStarted) return
        bridgeInstallStarted = true
        runOnMain {
        val controller = runtime(context).webExtensionController
        controller.installBuiltIn("resource://android/assets/connector-bridge/")
            .accept(
                { extension ->
                    if (extension == null) {
                        bridgeInstallStarted = false
                        return@accept
                    }
                    extension.setMessageDelegate(
                        object : WebExtension.MessageDelegate {
                            override fun onConnect(port: WebExtension.Port) {
                                bridgePort = port
                                port.setDelegate(
                                    object : WebExtension.PortDelegate {
                                        override fun onPortMessage(
                                            message: Any,
                                            port: WebExtension.Port,
                                        ) {
                                            bridgeMessageHandler?.invoke(
                                                message.toString(),
                                            )
                                        }

                                        override fun onDisconnect(
                                            port: WebExtension.Port,
                                        ) {
                                            if (bridgePort === port) {
                                                bridgePort = null
                                            }
                                        }
                                    },
                                )
                            }

                            override fun onMessage(
                                nativeApp: String,
                                message: Any,
                                sender: WebExtension.MessageSender,
                            ): GeckoResult<Any> {
                                bridgeMessageHandler?.invoke(message.toString())
                                return GeckoResult.fromValue(null)
                            }
                        },
                        "browser",
                    )
                },
                { error ->
                    bridgeInstallStarted = false
                    Log.w(TAG, "connector bridge install failed: " +
                        describeError(error))
                },
            )
        }
    }

    // ---- Built-in fake-location profile ------------------------------
    // Content script on every page applies geolocation + timezone +
    // language; native sends the profile over the "fake-location"
    // port and the background stores it for document_start use.
    @Volatile
    var fakeLocationPort: WebExtension.Port? = null
    @Volatile
    private var fakeLocationInstallStarted = false
    @Volatile
    private var pendingFakeLocationProfile: JSONObject? = null

    @Synchronized
    fun ensureFakeLocation(context: Context) {
        if (fakeLocationInstallStarted) return
        fakeLocationInstallStarted = true
        runOnMain {
        runtime(context).webExtensionController
            .installBuiltIn("resource://android/assets/fake-location/")
            .accept(
                { extension ->
                    if (extension == null) {
                        fakeLocationInstallStarted = false
                        return@accept
                    }
                    extension.setMessageDelegate(
                        object : WebExtension.MessageDelegate {
                            override fun onConnect(port: WebExtension.Port) {
                                fakeLocationPort = port
                                port.setDelegate(
                                    object : WebExtension.PortDelegate {
                                        override fun onPortMessage(
                                            message: Any,
                                            port: WebExtension.Port,
                                        ) {
                                        }

                                        override fun onDisconnect(
                                            port: WebExtension.Port,
                                        ) {
                                            if (fakeLocationPort === port) {
                                                fakeLocationPort = null
                                            }
                                        }
                                    },
                                )
                                pendingFakeLocationProfile?.let { profile ->
                                    runCatching { port.postMessage(profile) }
                                }
                            }

                            override fun onMessage(
                                nativeApp: String,
                                message: Any,
                                sender: WebExtension.MessageSender,
                            ): GeckoResult<Any> = GeckoResult.fromValue(null)
                        },
                        "fake-location",
                    )
                },
                { error ->
                    fakeLocationInstallStarted = false
                    Log.w(TAG, "fake location install failed: " +
                        describeError(error))
                },
            )
        }
    }

    /** Send the account profile (init script + structured config). */
    fun sendFakeLocationProfile(script: String?, configJson: String?) {
        val config = configJson?.takeIf { it.isNotBlank() }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        // Port.postMessage takes a JSONObject, not a JSON string; the
        // background script accepts the object form directly.
        val message = JSONObject().apply {
            put("type", "fake-location-config")
            put("script", script ?: "")
            if (config != null) put("config", config)
        }
        pendingFakeLocationProfile = message
        fakeLocationPort?.let { port ->
            runCatching { port.postMessage(message) }
        }
    }

    /** Ask the bridge content script to probe connector status. */
    fun sendBridgeMessage(json: String): Boolean {
        val port = bridgePort ?: return false
        return runCatching { port.postMessage(JSONObject(json)); true }
            .getOrDefault(false)
    }
}

/**
 * Chrome zip/crx -> Firefox XPI converter:
 * - strips the CRX2/CRX3 header,
 * - finds manifest.json (root or one wrapper folder),
 * - adds browser_specific_settings.gecko.id when missing,
 * - rewrites background.service_worker to background.scripts, merging
 *   with any scripts already declared, preserving type:"module", and
 *   flattening static importScripts() calls (which do not exist in a
 *   Firefox event page) into the ordered scripts list,
 * - keeps declarative_net_request (Firefox supports it) instead of
 *   dropping it with the Chrome-only keys,
 * - drops Chrome-only keys/permissions Firefox does not know, and
 *   records every dropped key/permission in [lastConversion] (also
 *   logged and shipped inside the XPI as a notes file) so a broken
 *   conversion is diagnosable instead of silent.
 */
object ChromeToXpiConverter {
    private const val TAG = "ChromeToXpi"

    data class ConversionInfo(
        val notes: List<String>,
        val popupPath: String?,
        val optionsPath: String?,
    )

    /** Notes + manifest paths from the most recent [convert] call. */
    @Volatile
    var lastConversion: ConversionInfo? = null
        private set

    val lastConversionNotes: List<String>
        get() = lastConversion?.notes ?: emptyList()

    // Chrome-only manifest keys. declarative_net_request is NOT here:
    // Firefox has supported it since 113 and dropping it silently
    // disabled every DNR-based blocker converted from Chrome.
    private val chromeOnlyKeys = listOf(
        "update_url", "key", "oauth2", "sandbox", "side_panel",
        "tts_engine", "file_browser_handlers",
        "chrome_settings_overrides", "input_components", "nacl_modules",
        "platforms", "requirements", "spellcheck", "system_indicator",
        "automation", "certificate_provider", "declarative_content",
        "file_system_provider_capabilities", "import", "kiosk",
        "kiosk_enabled", "minimum_chrome_version", "natively_connectable",
        "offline_enabled", "sockets", "usb_printers",
    )

    // Permissions Firefox (Gecko 162) actually knows, per MDN
    // manifest.json/permissions + optional_permissions. Chrome-only
    // permissions (tabCapture, desktopCapture, system.*, enterprise.*,
    // background, contentSettings, pageCapture, ...) make Gecko reject
    // or warn on the whole manifest, so unknown names are dropped and
    // recorded; host patterns are always kept.
    private val firefoxPermissions = setOf(
        "activeTab", "alarms", "bookmarks", "browserSettings",
        "browsingData", "captivePortal", "clipboardRead",
        "clipboardWrite", "contextMenus", "contextualIdentities",
        "cookies", "debugger", "declarativeNetRequest",
        "declarativeNetRequestFeedback",
        "declarativeNetRequestWithHostAccess", "devtools", "dns",
        "downloads", "downloads.open", "find", "geolocation", "history",
        "identity", "idle", "management", "menus",
        "menus.overrideContext", "nativeMessaging", "notifications",
        "pkcs11", "privacy", "proxy", "publicSuffix", "scripting",
        "search", "sessions", "storage", "tabGroups", "tabHide", "tabs",
        "theme", "topSites", "unlimitedStorage", "userScripts",
        "webNavigation", "webRequest", "webRequestAuthProvider",
        "webRequestBlocking", "webRequestFilterResponse",
        "webRequestFilterResponse.serviceWorkerScript",
    )

    private const val MAX_PACKAGE_BYTES = 50L * 1024 * 1024
    private const val MAX_ENTRIES = 2_000
    private const val MAX_ENTRY_BYTES = 50L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 150L * 1024 * 1024
    private const val NOTES_FILE = "multi-muse-conversion-notes.txt"

    private fun popupPathOf(manifest: JSONObject): String? =
        listOf("action", "browser_action", "page_action")
            .firstNotNullOfOrNull { key ->
                manifest.optJSONObject(key)
                    ?.optString("default_popup")
                    ?.trim()?.trimStart('/')
                    ?.takeIf { it.isNotBlank() }
            }

    private fun optionsPathOf(manifest: JSONObject): String? =
        manifest.optJSONObject("options_ui")?.optString("page")
            ?.trim()?.trimStart('/')?.takeIf { it.isNotBlank() }
            ?: manifest.optString("options_page")
                .trim().trimStart('/').takeIf { it.isNotBlank() }

    /**
     * Manifest popup/options paths from an existing package file
     * (.xpi/.zip/.crx) without converting it, so a signed XPI install
     * can still record its popup path. Nulls when unreadable.
     */
    fun manifestPaths(source: File): Pair<String?, String?> {
        return try {
            if (!source.isFile || source.length() !in 1..MAX_PACKAGE_BYTES) {
                return null to null
            }
            val zipBytes = stripCrxHeader(source.readBytes())
            var wrapped: JSONObject? = null
            ZipInputStream(zipBytes.inputStream()).use { zip ->
                var entry: ZipEntry? = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.replace('\\', '/')
                    val isRoot = name == "manifest.json"
                    val isWrapped = name.endsWith("/manifest.json") &&
                        name.count { it == '/' } == 1
                    if (!entry.isDirectory && (isRoot || isWrapped)) {
                        val data = readLimited(zip, 5L * 1024 * 1024, name)
                        val manifest = JSONObject(String(data, Charsets.UTF_8))
                        if (isRoot) {
                            return popupPathOf(manifest) to
                                optionsPathOf(manifest)
                        }
                        if (wrapped == null) wrapped = manifest
                    }
                    entry = zip.nextEntry
                }
            }
            val manifest = wrapped ?: return null to null
            popupPathOf(manifest) to optionsPathOf(manifest)
        } catch (_: Throwable) {
            null to null
        }
    }

    fun convert(context: Context, source: File): File {
        require(source.length() in 1..MAX_PACKAGE_BYTES) {
            "File ekstensi terlalu besar (maks 50 MB)"
        }
        val bytes = source.readBytes()
        val zipBytes = stripCrxHeader(bytes)
        val entries = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    require(entries.size < MAX_ENTRIES) {
                        "Paket ekstensi punya terlalu banyak file"
                    }
                    val name = entry.name.replace('\\', '/')
                    require(!name.startsWith("/") && !name.contains("../")) { "Unsafe path in package: $name" }
                    // Zip-bomb guard: cap each entry and the total
                    // uncompressed size while reading, not after.
                    val data = readLimited(zip, MAX_ENTRY_BYTES, name)
                    totalBytes += data.size
                    require(totalBytes <= MAX_TOTAL_BYTES) {
                        "Paket ekstensi terlalu besar setelah diekstrak (zip bomb?)"
                    }
                    entries[name] = data
                }
                entry = zip.nextEntry
            }
        }
        val manifestPath = entries.keys.firstOrNull { it == "manifest.json" }
            ?: entries.keys.firstOrNull { it.endsWith("/manifest.json") && it.count { c -> c == '/' } == 1 }
            ?: throw IllegalArgumentException("manifest.json not found in package")
        val prefix = manifestPath.removeSuffix("manifest.json")
        val manifest = JSONObject(String(entries.getValue(manifestPath), Charsets.UTF_8))
        val notes = mutableListOf<String>()
        val modifiedFiles = HashMap<String, ByteArray>()
        transformManifest(
            manifest, entries, prefix, zipBytes, notes, modifiedFiles,
        )
        val info = ConversionInfo(
            notes.toList(), popupPathOf(manifest), optionsPathOf(manifest),
        )
        lastConversion = info
        info.notes.forEach { Log.w(TAG, it) }

        val outDir = File(context.cacheDir, "gecko-spike").apply { mkdirs() }
        val out = File(outDir, "converted-${System.currentTimeMillis()}.xpi")
        ZipOutputStream(FileOutputStream(out)).use { zip ->
            for ((name, data) in entries) {
                if (!name.startsWith(prefix)) continue
                val rel = name.removePrefix(prefix)
                if (rel.startsWith("_metadata/")) continue
                zip.putNextEntry(ZipEntry(rel))
                zip.write(
                    when {
                        rel == "manifest.json" ->
                            manifest.toString().toByteArray(Charsets.UTF_8)
                        modifiedFiles.containsKey(rel) ->
                            modifiedFiles.getValue(rel)
                        else -> data
                    },
                )
                zip.closeEntry()
            }
            if (info.notes.isNotEmpty() &&
                !entries.containsKey(prefix + NOTES_FILE)
            ) {
                zip.putNextEntry(ZipEntry(NOTES_FILE))
                zip.write(
                    ("Konversi Chrome -> XPI oleh Multi Muse. " +
                        "Catatan (izin/kunci yang dibuang atau diubah):\n" +
                        info.notes.joinToString("\n") { "- $it" } + "\n")
                        .toByteArray(Charsets.UTF_8),
                )
                zip.closeEntry()
            }
        }
        return out
    }

    private fun readLimited(
        zip: ZipInputStream,
        maxBytes: Long,
        name: String,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            total += read
            require(total <= maxBytes) {
                "File $name di dalam paket terlalu besar (zip bomb?)"
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    internal fun transformManifest(
        manifest: JSONObject,
        entries: Map<String, ByteArray> = emptyMap(),
        prefix: String = "",
        packageBytes: ByteArray = ByteArray(0),
        notes: MutableList<String> = mutableListOf(),
        modifiedFiles: MutableMap<String, ByteArray> = mutableMapOf(),
    ) {
        val settings = manifest.optJSONObject("browser_specific_settings") ?: JSONObject()
        val gecko = settings.optJSONObject("gecko") ?: JSONObject()
        if (gecko.optString("id").isBlank()) {
            val slug = manifest.optString("name", "extension")
                .lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
                .ifBlank { "extension" }
            // Unique id from content/key hash: two different extensions
            // that share a display name must not collide, and the same
            // Chrome "key" keeps a stable id across versions.
            val keyMaterial = manifest.optString("key")
                .takeIf { it.isNotBlank() }
                ?.toByteArray(Charsets.UTF_8)
                ?: packageBytes
            val hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(keyMaterial)
                .joinToString("") { "%02x".format(it) }
                .take(16)
            gecko.put("id", "$slug-$hash@multi-muse.local")
        }
        settings.put("gecko", gecko)
        if (!settings.has("gecko_android")) settings.put("gecko_android", JSONObject())
        manifest.put("browser_specific_settings", settings)

        transformBackground(manifest, entries, prefix, notes, modifiedFiles)
        val needsDnrPermission = validateDeclarativeNetRequest(
            manifest, entries, prefix, notes,
        )

        for (key in chromeOnlyKeys) {
            if (manifest.has(key)) {
                manifest.remove(key)
                notes += "Kunci khusus Chrome dibuang: $key"
            }
        }
        for (field in listOf("permissions", "optional_permissions")) {
            val array = manifest.optJSONArray(field) ?: continue
            val kept = org.json.JSONArray()
            val seen = HashSet<String>()
            for (i in 0 until array.length()) {
                val value = array.optString(i).trim()
                val isHostPattern = value == "<all_urls>" ||
                    value.contains("://") || value.startsWith("*://")
                when {
                    value.isBlank() -> Unit
                    !seen.add(value) -> Unit
                    isHostPattern || value in firefoxPermissions ->
                        kept.put(value)
                    else -> notes +=
                        "Izin tidak dikenal Firefox dibuang dari $field: $value"
                }
            }
            manifest.put(field, kept)
        }
        // userScripts is optional-only in Firefox: declaring it in
        // permissions makes the manifest invalid there.
        moveUserScriptsToOptional(manifest, notes)
        for (field in listOf("host_permissions", "optional_host_permissions")) {
            val array = manifest.optJSONArray(field) ?: continue
            val kept = org.json.JSONArray()
            val seen = HashSet<String>()
            for (i in 0 until array.length()) {
                val value = array.optString(i).trim()
                val isHostPattern = value == "<all_urls>" ||
                    value.contains("://")
                when {
                    value.isBlank() -> Unit
                    !seen.add(value) -> Unit
                    isHostPattern -> kept.put(value)
                    else -> notes +=
                        "Nilai bukan pola host dibuang dari $field: $value"
                }
            }
            manifest.put(field, kept)
        }
        if (needsDnrPermission) {
            val permissions = manifest.optJSONArray("permissions")
                ?: org.json.JSONArray().also {
                    manifest.put("permissions", it)
                }
            val present = (0 until permissions.length())
                .map { permissions.optString(it) }.toSet()
            if ("declarativeNetRequest" !in present &&
                "declarativeNetRequestWithHostAccess" !in present
            ) {
                permissions.put("declarativeNetRequest")
                notes += "Izin declarativeNetRequest ditambahkan: " +
                    "manifest memakai declarative_net_request tanpa izinnya"
            }
        }
    }

    private fun moveUserScriptsToOptional(
        manifest: JSONObject,
        notes: MutableList<String>,
    ) {
        val permissions = manifest.optJSONArray("permissions") ?: return
        val values = (0 until permissions.length())
            .map { permissions.optString(it) }
        if ("userScripts" !in values) return
        manifest.put(
            "permissions",
            org.json.JSONArray(values.filter { it != "userScripts" }),
        )
        val optional = manifest.optJSONArray("optional_permissions")
            ?: org.json.JSONArray().also {
                manifest.put("optional_permissions", it)
            }
        val optionalValues = (0 until optional.length())
            .map { optional.optString(it) }
        if ("userScripts" !in optionalValues) optional.put("userScripts")
        notes += "Izin userScripts dipindah ke optional_permissions " +
            "(optional-only di Firefox)"
    }

    /**
     * Keep declarative_net_request, but only in a shape Firefox can
     * load: malformed objects and rule resources pointing at missing
     * files are dropped (and recorded) instead of failing the whole
     * install. Returns true when a DNR permission must be present.
     */
    private fun validateDeclarativeNetRequest(
        manifest: JSONObject,
        entries: Map<String, ByteArray>,
        prefix: String,
        notes: MutableList<String>,
    ): Boolean {
        if (!manifest.has("declarative_net_request") ||
            manifest.isNull("declarative_net_request")
        ) {
            return false
        }
        val dnr = manifest.optJSONObject("declarative_net_request")
        val resources = dnr?.optJSONArray("rule_resources")
        if (dnr == null || resources == null) {
            manifest.remove("declarative_net_request")
            notes += "declarative_net_request tidak valid dibuang " +
                "(bukan objek dengan rule_resources)"
            return false
        }
        val kept = org.json.JSONArray()
        for (i in 0 until resources.length()) {
            val resource = resources.optJSONObject(i)
            val path = resource?.optString("path")?.trim().orEmpty()
            val id = resource?.optString("id")?.trim().orEmpty()
            when {
                resource == null || path.isBlank() || id.isBlank() ->
                    notes += "rule_resources declarative_net_request " +
                        "tidak valid dibuang (tanpa id/path)"
                entries.isNotEmpty() &&
                    normalizePath(path)?.let { normalized ->
                        !entries.containsKey(prefix + normalized) &&
                            !entries.containsKey(normalized)
                    } != false ->
                    notes += "rule_resources declarative_net_request " +
                        "dibuang, file tidak ada di paket: $path"
                else -> kept.put(resource)
            }
        }
        if (kept.length() == 0) {
            manifest.remove("declarative_net_request")
            notes += "declarative_net_request dibuang: " +
                "tidak ada rule_resources yang valid"
            return false
        }
        dnr.put("rule_resources", kept)
        manifest.put("declarative_net_request", dnr)
        return true
    }

    private fun transformBackground(
        manifest: JSONObject,
        entries: Map<String, ByteArray>,
        prefix: String,
        notes: MutableList<String>,
        modifiedFiles: MutableMap<String, ByteArray>,
    ) {
        val background = manifest.optJSONObject("background") ?: return
        val worker = background.optString("service_worker").trim()
        val type = background.optString("type").trim()
        val existingScripts = mutableListOf<String>()
        background.optJSONArray("scripts")?.let { array ->
            for (i in 0 until array.length()) {
                val value = array.optString(i).trim()
                if (value.isNotBlank()) {
                    existingScripts += value
                } else {
                    notes += "Entri background.scripts kosong dibuang"
                }
            }
        }
        if (worker.isBlank()) {
            // Already Firefox-shaped (scripts/page). Only "module" is
            // a type Firefox understands; anything else is dropped.
            if (type.isNotBlank() && type != "module") {
                background.remove("type")
                notes += "background.type \"$type\" dibuang " +
                    "(Firefox hanya mengenal \"module\")"
            }
            return
        }
        background.remove("service_worker")
        // Merge, never overwrite: a dual-target manifest may declare
        // both background.scripts (Firefox) and service_worker
        // (Chrome); the old converter replaced scripts with just the
        // worker and lost the Firefox entry points.
        val merged = LinkedHashSet<String>()
        merged.addAll(existingScripts)
        if (existingScripts.isNotEmpty()) {
            notes += "background.scripts lama digabung dengan " +
                "service_worker (bukan ditimpa): " +
                existingScripts.joinToString(", ")
        }
        if (type == "module") {
            // Preserve type:"module": dropping it made every static
            // import in the worker a syntax error in the event page.
            // Module workers cannot use importScripts, and their
            // static imports resolve relative to the script in
            // Firefox, so no flattening is needed or possible.
            val workerRel = normalizePath(worker) ?: worker
            val source = entries[prefix + workerRel]
                ?: entries[workerRel]
            if (source != null &&
                parseImportScripts(String(source, Charsets.UTF_8))
                    .calls.isNotEmpty()
            ) {
                notes += "importScripts di service worker module " +
                    "$worker tidak didukung Firefox dan tidak diuraikan"
            }
            if (source == null && entries.isNotEmpty()) {
                notes += "File service worker tidak ditemukan di paket: $worker"
            }
            merged.add(workerRel)
        } else {
            if (type.isNotBlank() && type != "classic") {
                notes += "background.type \"$type\" dibuang " +
                    "(Firefox hanya mengenal \"module\")"
            }
            background.remove("type")
            val workerRel = normalizePath(worker) ?: worker
            val source = entries[prefix + workerRel]
                ?: entries[workerRel]
            if (source == null) {
                if (entries.isNotEmpty()) {
                    notes += "File service worker tidak ditemukan " +
                        "di paket: $worker"
                }
                merged.add(workerRel)
            } else {
                // importScripts() does not exist in a Firefox event
                // page: flatten static calls into the ordered
                // scripts list (imports first, worker last) and
                // strip the calls from every shipped file, or the
                // background dies with a ReferenceError. Recursive:
                // an imported file may itself importScripts().
                val flattened = mutableListOf<String>()
                val visited = HashSet<String>()
                fun flattenImports(fileRel: String, fileSource: ByteArray) {
                    if (!visited.add(fileRel)) return
                    val parsed = parseImportScripts(
                        String(fileSource, Charsets.UTF_8),
                    )
                    for (call in parsed.calls) {
                        if (call.dynamic) {
                            notes += "importScripts dinamis di $fileRel " +
                                "tidak bisa diuraikan; panggilan diganti " +
                                "peringatan konsol"
                            continue
                        }
                        for (path in call.paths) {
                            val resolved = resolveRelative(fileRel, path)
                            val resolvedSource = resolved?.let {
                                entries[prefix + it] ?: entries[it]
                            }
                            when {
                                resolved == null -> notes +=
                                    "importScripts dilewati (path " +
                                        "eksternal atau keluar paket): $path"
                                entries.isNotEmpty() &&
                                    resolvedSource == null ->
                                    notes += "importScripts dilewati, " +
                                        "file tidak ada di paket: $path"
                                else -> {
                                    if (resolvedSource != null) {
                                        flattenImports(
                                            resolved, resolvedSource,
                                        )
                                    }
                                    flattened += resolved
                                    merged.add(resolved)
                                }
                            }
                        }
                    }
                    if (parsed.calls.isNotEmpty()) {
                        modifiedFiles[fileRel] =
                            parsed.rewritten.toByteArray(Charsets.UTF_8)
                    }
                }
                flattenImports(workerRel, source)
                if (flattened.isNotEmpty()) {
                    notes += "importScripts statis di $workerRel " +
                        "diuraikan menjadi background.scripts " +
                        "berurutan: " + flattened.joinToString(", ")
                }
                merged.add(workerRel)
            }
        }
        background.put("scripts", org.json.JSONArray(merged.toList()))
    }

    /** Normalize a package-relative path; null when it escapes root. */
    private fun normalizePath(path: String): String? {
        val stack = mutableListOf<String>()
        for (segment in path.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) return null
                    stack.removeAt(stack.lastIndex)
                }
                else -> stack += segment
            }
        }
        return stack.joinToString("/").takeIf { it.isNotBlank() }
    }

    private fun resolveRelative(baseFileRel: String, ref: String): String? {
        val clean = ref.substringBefore('?').substringBefore('#').trim()
        if (clean.isBlank() || clean.contains("://") ||
            clean.startsWith("data:") || clean.startsWith("blob:")
        ) {
            return null
        }
        if (clean.startsWith("/")) return normalizePath(clean)
        val dir = baseFileRel.substringBeforeLast('/', "")
        return normalizePath(if (dir.isEmpty()) clean else "$dir/$clean")
    }

    private data class ImportCall(
        val paths: List<String>,
        val dynamic: Boolean,
    )

    private data class ImportParse(
        val calls: List<ImportCall>,
        val rewritten: String,
    )

    /**
     * Find importScripts(...) calls outside comments/strings. A call
     * whose arguments are all string literals is static and can be
     * flattened; anything else is dynamic. Calls are replaced in
     * [ImportParse.rewritten] (comment for static, console.warn for
     * dynamic, `undefined` in expression position) because the
     * function itself does not exist in a Firefox event page.
     */
    private fun parseImportScripts(source: String): ImportParse {
        if (!source.contains("importScripts")) {
            return ImportParse(emptyList(), source)
        }
        val calls = mutableListOf<ImportCall>()
        val rewritten = StringBuilder()
        var copied = 0
        var i = 0
        val keyword = "importScripts"
        while (i < source.length) {
            val skipped = skipCommentOrString(source, i)
            if (skipped > i) {
                i = skipped
                continue
            }
            if (source.startsWith(keyword, i) &&
                (i == 0 || !isIdentChar(source[i - 1])) &&
                (i + keyword.length >= source.length ||
                    !isIdentChar(source[i + keyword.length]))
            ) {
                var j = i + keyword.length
                while (j < source.length && source[j].isWhitespace()) j++
                // importScripts?.(...) still throws ReferenceError
                // for an undeclared name in an event page.
                if (j + 1 < source.length && source[j] == '?' &&
                    source[j + 1] == '.'
                ) {
                    j += 2
                    while (j < source.length &&
                        source[j].isWhitespace()
                    ) j++
                }
                if (j < source.length && source[j] == '(') {
                    val parsed = parseImportArgs(source, j)
                    if (parsed != null) {
                        val (call, end) = parsed
                        calls += call
                        rewritten.append(source, copied, i)
                        rewritten.append(
                            replacementFor(source, i, call),
                        )
                        copied = end
                        i = end
                        continue
                    }
                }
            }
            i++
        }
        rewritten.append(source, copied, source.length)
        return ImportParse(calls, rewritten.toString())
    }

    private fun replacementFor(
        source: String,
        callStart: Int,
        call: ImportCall,
    ): String {
        var k = callStart - 1
        while (k >= 0 && source[k].isWhitespace()) k--
        // self.importScripts(...) / globalThis.importScripts(...):
        // the replacement sits after a dot, so it must be a member
        // expression (self.undefined), not a statement.
        val afterDot = k >= 0 && source[k] == '.'
        val inExpression = afterDot ||
            (k >= 0 && source[k] in "=(:,!&|?+-*/%<>^~")
        return when {
            afterDot ->
                "undefined /* Multi Muse: importScripts tidak ada " +
                    "di event page Firefox */"
            call.dynamic && inExpression ->
                "(console.warn(\"Multi Muse: importScripts dinamis " +
                    "tidak didukung di event page Firefox\"), undefined)"
            call.dynamic ->
                "console.warn(\"Multi Muse: importScripts dinamis " +
                    "tidak didukung di event page Firefox\");"
            inExpression ->
                "undefined /* Multi Muse: importScripts diuraikan " +
                    "ke background.scripts */"
            else ->
                "/* Multi Muse: importScripts diuraikan ke " +
                    "background.scripts */;"
        }
    }

    /** Parse "(args)" starting at the '('; null when unbalanced. */
    private fun parseImportArgs(
        source: String,
        openParen: Int,
    ): Pair<ImportCall, Int>? {
        val paths = mutableListOf<String>()
        var dynamic = false
        var depth = 0
        var i = openParen
        while (i < source.length) {
            val c = source[i]
            when {
                c == '/' && i + 1 < source.length &&
                    (source[i + 1] == '/' || source[i + 1] == '*') ->
                    i = skipCommentOrString(source, i)
                c == '\'' || c == '"' || c == '`' -> {
                    val literal = readStringLiteral(source, i)
                        ?: return null
                    if (depth == 1) {
                        if (literal.first == null) {
                            dynamic = true
                        } else {
                            paths += literal.first!!
                        }
                    } else {
                        dynamic = true
                    }
                    i = literal.second
                }
                c == '(' || c == '[' || c == '{' -> {
                    if (depth >= 1) dynamic = true
                    depth++
                    i++
                }
                c == ')' || c == ']' || c == '}' -> {
                    depth--
                    i++
                    if (depth == 0) {
                        return ImportCall(paths, dynamic) to i
                    }
                    if (depth < 0) return null
                }
                c == ',' || c.isWhitespace() -> i++
                else -> {
                    // Identifier, number, operator: not a static list.
                    dynamic = true
                    i++
                }
            }
        }
        return null
    }

    /**
     * Read a string/template literal at [start]; returns the decoded
     * value (null for a template with ${} interpolation) and the
     * index just past the closing quote. Null when unterminated.
     */
    private fun readStringLiteral(
        source: String,
        start: Int,
    ): Pair<String?, Int>? {
        val quote = source[start]
        val value = StringBuilder()
        var interpolated = false
        var i = start + 1
        while (i < source.length) {
            val c = source[i]
            when {
                c == '\\' && i + 1 < source.length -> {
                    value.append(
                        when (val esc = source[i + 1]) {
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            else -> esc
                        },
                    )
                    i += 2
                }
                c == quote -> return (if (interpolated) null
                    else value.toString()) to (i + 1)
                quote == '`' && c == '$' && i + 1 < source.length &&
                    source[i + 1] == '{' -> {
                    interpolated = true
                    i += 2
                }
                quote != '`' && c == '\n' -> return null
                else -> {
                    value.append(c)
                    i++
                }
            }
        }
        return null
    }

    /** Index past a comment/string starting at [i], or [i] itself. */
    private fun skipCommentOrString(source: String, i: Int): Int {
        if (i >= source.length) return i
        val c = source[i]
        if (c == '/' && i + 1 < source.length) {
            if (source[i + 1] == '/') {
                val end = source.indexOf('\n', i)
                return if (end < 0) source.length else end
            }
            if (source[i + 1] == '*') {
                val end = source.indexOf("*/", i + 2)
                return if (end < 0) source.length else end + 2
            }
        }
        if (c == '\'' || c == '"' || c == '`') {
            return readStringLiteral(source, i)?.second ?: source.length
        }
        return i
    }

    private fun isIdentChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '$'

    internal fun stripCrxHeader(bytes: ByteArray): ByteArray {
        if (bytes.size < 16 || bytes[0] != 'C'.code.toByte() || bytes[1] != 'r'.code.toByte() ||
            bytes[2] != '2'.code.toByte() || bytes[3] != '4'.code.toByte()
        ) {
            return bytes // plain zip
        }
        fun le32(offset: Int): Int =
            (bytes[offset].toInt() and 0xff) or
                ((bytes[offset + 1].toInt() and 0xff) shl 8) or
                ((bytes[offset + 2].toInt() and 0xff) shl 16) or
                ((bytes[offset + 3].toInt() and 0xff) shl 24)
        return when (le32(4)) {
            2 -> {
                val pubKeyLen = le32(8)
                val sigLen = le32(12)
                bytes.copyOfRange(16 + pubKeyLen + sigLen, bytes.size)
            }
            3 -> {
                val headerLen = le32(8)
                bytes.copyOfRange(12 + headerLen, bytes.size)
            }
            else -> throw IllegalArgumentException("Unsupported CRX version")
        }
    }
}
