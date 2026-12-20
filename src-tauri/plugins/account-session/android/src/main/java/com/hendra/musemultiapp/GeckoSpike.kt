package com.hendra.musemultiapp

import com.hendra.musemultiapp.session.BuildConfig

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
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
     * a code/state, other throwables their class and message chain. */
    fun describeError(error: Throwable?): String {
        if (error == null) return "GeckoView menolak instalasi tanpa rincian error"
        if (error is WebExtension.InstallException) {
            return "Instalasi ditolak GeckoView (code=${error.code}, state=${error.state})" +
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
            val detail = (permissions + origins + dataCollection)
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
        return runtime(context).webExtensionController.install(
            uri,
            WebExtensionController.INSTALLATION_METHOD_FROM_FILE,
        )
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
                val xpi = ChromeToXpiConverter.convert(context, source)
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
                                    restoreSignaturePref()
                                    if (ext != null) onDone(Result.success(ext))
                                    else onDone(Result.failure(IllegalStateException("Install returned no extension")))
                                },
                                { error ->
                                    restoreSignaturePref()
                                    onDone(Result.failure(error ?: IllegalStateException("Unsigned install failed")))
                                },
                            )
                        },
                        { error ->
                            onDone(Result.failure(error ?: IllegalStateException("Could not set unsigned pref")))
                        },
                    )
            } catch (t: Throwable) {
                onDone(Result.failure(t))
            }
        }.start()
    }

    private fun restoreSignaturePref() {
        try {
            GeckoPreferenceController.setGeckoPref(
                "xpinstall.signatures.required", true,
                GeckoPreferenceController.PREF_BRANCH_USER,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "restore signature pref failed", t)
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
            installSigned(context, Uri.fromFile(source).toString()).accept(
                { ext ->
                    if (ext != null) onDone(Result.success(ext))
                    else onDone(Result.failure(IllegalStateException("Install returned no extension")))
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
                when {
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
                        installFromFile(context, file, onDone)
                    }
                }
            } catch (t: Throwable) {
                onDone(Result.failure(t))
            }
        }.start()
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

    private fun downloadToCache(context: Context, url: String): File {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 60000
        connection.instanceFollowRedirects = true
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Unduhan gagal: HTTP ${connection.responseCode}")
            }
            val name = Uri.parse(url).lastPathSegment
                ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                ?.takeIf { it.contains('.') } ?: "extension.zip"
            val out = File(
                File(context.cacheDir, "gecko-spike").apply { mkdirs() },
                "download-${System.currentTimeMillis()}-$name",
            )
            connection.inputStream.use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            if (out.length() == 0L) throw IllegalStateException("Unduhan kosong")
            if (out.length() > 50L * 1024 * 1024) {
                out.delete()
                throw IllegalStateException("File ekstensi terlalu besar (maks 50 MB)")
            }
            return out
        } finally {
            connection.disconnect()
        }
    }

    fun setEnabled(
        context: Context,
        id: String,
        enabled: Boolean,
        onDone: (Result<WebExtension>) -> Unit,
    ) {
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
                    if (ext != null) onDone(Result.success(ext))
                    else onDone(Result.failure(IllegalStateException("GeckoView tidak mengembalikan ekstensi")))
                },
                { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal mengubah status ekstensi"))) },
            )
        }, { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal memuat ekstensi"))) })
    }

    fun uninstall(
        context: Context,
        id: String,
        onDone: (Result<Unit>) -> Unit,
    ) {
        installedExtensions(context).accept({ extensions ->
            val extension = extensions?.firstOrNull { it.id == id }
            if (extension == null) {
                onDone(Result.failure(IllegalStateException("Ekstensi tidak ditemukan: $id")))
                return@accept
            }
            runtime(context).webExtensionController.uninstall(extension).accept(
                { onDone(Result.success(Unit)) },
                { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal menghapus ekstensi"))) },
            )
        }, { error -> onDone(Result.failure(error ?: IllegalStateException("Gagal memuat ekstensi"))) })
    }

    fun installedExtensions(context: Context): GeckoResult<List<WebExtension>> {
        return runtime(context).webExtensionController.list()
    }
}

/**
 * Minimal Chrome zip/crx -> Firefox XPI converter:
 * - strips the CRX2/CRX3 header,
 * - finds manifest.json (root or one wrapper folder),
 * - adds browser_specific_settings.gecko.id when missing,
 * - rewrites background.service_worker to background.scripts,
 * - drops Chrome-only keys that break Firefox manifest parsing.
 * No code is modified beyond the manifest.
 */
object ChromeToXpiConverter {
    private val chromeOnlyKeys = listOf(
        "update_url", "key", "oauth2", "sandbox", "side_panel",
        "declarative_net_request", "tts_engine", "file_browser_handlers",
    )

    fun convert(context: Context, source: File): File {
        val bytes = source.readBytes()
        val zipBytes = stripCrxHeader(bytes)
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.replace('\\', '/')
                    require(!name.startsWith("/") && !name.contains("../")) { "Unsafe path in package: $name" }
                    entries[name] = zip.readBytes()
                }
                entry = zip.nextEntry
            }
        }
        val manifestPath = entries.keys.firstOrNull { it == "manifest.json" }
            ?: entries.keys.firstOrNull { it.endsWith("/manifest.json") && it.count { c -> c == '/' } == 1 }
            ?: throw IllegalArgumentException("manifest.json not found in package")
        val prefix = manifestPath.removeSuffix("manifest.json")
        val manifest = JSONObject(String(entries.getValue(manifestPath), Charsets.UTF_8))
        transformManifest(manifest)

        val outDir = File(context.cacheDir, "gecko-spike").apply { mkdirs() }
        val out = File(outDir, "converted-${System.currentTimeMillis()}.xpi")
        ZipOutputStream(FileOutputStream(out)).use { zip ->
            for ((name, data) in entries) {
                if (!name.startsWith(prefix)) continue
                val rel = name.removePrefix(prefix)
                if (rel.startsWith("_metadata/")) continue
                zip.putNextEntry(ZipEntry(rel))
                zip.write(if (rel == "manifest.json") manifest.toString().toByteArray(Charsets.UTF_8) else data)
                zip.closeEntry()
            }
        }
        return out
    }

    internal fun transformManifest(manifest: JSONObject) {
        val settings = manifest.optJSONObject("browser_specific_settings") ?: JSONObject()
        val gecko = settings.optJSONObject("gecko") ?: JSONObject()
        if (gecko.optString("id").isBlank()) {
            val slug = manifest.optString("name", "extension")
                .lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
                .ifBlank { "extension" }
            gecko.put("id", "$slug@multi-muse.local")
        }
        settings.put("gecko", gecko)
        if (!settings.has("gecko_android")) settings.put("gecko_android", JSONObject())
        manifest.put("browser_specific_settings", settings)

        val background = manifest.optJSONObject("background")
        if (background != null && background.has("service_worker")) {
            val worker = background.optString("service_worker")
            background.remove("service_worker")
            background.remove("type")
            if (worker.isNotBlank()) {
                background.put("scripts", org.json.JSONArray().put(worker))
            }
        }
        for (key in chromeOnlyKeys) manifest.remove(key)
    }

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
