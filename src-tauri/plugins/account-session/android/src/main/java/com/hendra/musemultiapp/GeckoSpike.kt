package com.hendra.musemultiapp

import com.hendra.musemultiapp.session.BuildConfig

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
                // No UI attached: deny rather than silently install.
                GeckoResult.fromValue(
                    WebExtension.PermissionPromptResponse(false, false, false),
                )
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
                GeckoResult.fromValue(AllowOrDeny.DENY)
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
