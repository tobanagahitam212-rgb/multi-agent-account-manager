package com.hendra.musemultiapp


import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.Settings
import android.webkit.WebView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal object AccountSessionLanguage {
    private const val PREFS_NAME = "maam_ui_prefs"
    private const val PREF_ENGLISH_KEY = "ui_english"
    private const val PREF_LANGUAGE_KEY = "ui_language"

    // Legacy boolean: true for both Indonesian and English so older native
    // strings (text(zh, en)) never fall back to Mandarin. The real id/en
    // choice lives in [language]; new UI must use [textIdEn].
    @Volatile
    var english = true

    @Volatile
    var language: String = "id"

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // App languages are Indonesian/English only; never fall back to
        // the legacy Mandarin strings, even with a stale preference.
        english = true
        language = prefs.getString(PREF_LANGUAGE_KEY, null)
            ?.takeIf { it == "id" || it == "en" }
            ?: if (Locale.getDefault().language == "en") "en" else "id"
    }

    fun setEnglish(context: Context, value: Boolean, lang: String? = null) {
        english = value
        if (lang == "id" || lang == "en") {
            language = lang
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_ENGLISH_KEY, value)
            .putString(PREF_LANGUAGE_KEY, language)
            .apply()
    }

    fun text(chinese: String, english: String): String = if (this.english) english else chinese

    /** Indonesian/English strings for new native UI (no Mandarin). */
    fun textIdEn(indonesian: String, english: String): String =
        if (language == "en") english else indonesian

    fun localizeTitle(raw: String): String {
        if (!this.english) return raw
        return raw
            .replace("小豆 · 豆包", "Xiaodou · Doubao")
            .replace("小豆", "Xiaodou")
            .replace("已登录账号", "Signed-in account")
    }
}

@InvokeArg
class UiLanguageArgs {
    var english: Boolean = false
    var language: String? = null
}

@InvokeArg
class SubscribeEventsArgs {
    lateinit var channel: Channel
}

@InvokeArg
class OpenSessionArgs {
    var providerId: String = ""
    var providerName: String = ""
    var uuid: String = ""
    var alias: String = ""
    var autoAlias: Boolean = false
    var entryUrl: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var proxyUrl: String? = null
    var timezone: String? = null
    var timezoneInitScript: String? = null
    var fakeLocationJson: String? = null
    var switchSeq: Long = 0L
    var viewInstanceId: Long = 0L
    var isColdStart: Boolean = false
    var desktopBridgeScript: String? = null
    var extensionScript: String? = null
    var extensionPanelJson: String? = null
    var extensionsRoot: String? = null
}

@InvokeArg
class UpdateExtensionsArgs {
    var switchSeq: Long = 0L
    var extensionScript: String? = null
    var extensionPanelJson: String = "[]"
}

@InvokeArg
class EvalJsArgs {
    var switchSeq: Long = 0L
    var script: String = ""
}

@InvokeArg
class UpdateTitleArgs {
    var switchSeq: Long = 0L
    var title: String = ""
}

@InvokeArg
class CloseSessionArgs {
    var switchSeq: Long = 0L
}

@InvokeArg
class SaveDownloadArgs {
    var source: String = ""
    var filename: String = ""
    var mimeType: String = ""
}

@InvokeArg
class DeleteProfileArgs {
    var uuid: String = ""
}

@InvokeArg
class CopyProfileCookieArgs {
    var uuid: String = ""
    var url: String = ""
    var text: String? = null
}

@InvokeArg
class MobileCookieSpecArg {
    var name: String = ""
    var value: String = ""
    var domain: String = ""
    var path: String = "/"
    var secure: Boolean = true
    var httpOnly: Boolean = false
    var sameSite: String? = null
    var maxAgeSecs: Long? = null
}

@InvokeArg
class ImportProfileCookiesArgs {
    var uuid: String = ""
    var url: String = ""
    var cookies: Array<String> = emptyArray()
    var cookieSpecs: Array<MobileCookieSpecArg> = emptyArray()
    var clearHosts: Array<String> = emptyArray()
}

@InvokeArg
class ExportProfileCookiesArgs {
    var uuid: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var urls: Array<String> = emptyArray()
}

@InvokeArg
class OpenExternalUrlArgs {
    var url: String = ""
}

@InvokeArg
class FetchTextArgs {
    var url: String = ""
    var userAgent: String = ""
    var accept: String? = null
}

@InvokeArg
class HttpRequestArgs {
    var method: String = "GET"
    var url: String = ""
    var headers: Map<String, String>? = null
    var body: String? = null
}

@InvokeArg
class DownloadApkArgs {
    var url: String = ""
    var sha256: String? = null
    var filename: String = ""
    var userAgent: String = ""
}

@InvokeArg
class MockLocationArgs {
    var enabled: Boolean = false
    var latitude: Double = 0.0
    var longitude: Double = 0.0
    var accuracyM: Double = 25.0
}

@InvokeArg
class GeckoInstallExtensionArgs {
    var url: String? = null
    var path: String? = null
    var sourceUrl: String? = null
}

@InvokeArg
class GeckoExtensionIdArgs {
    var id: String = ""
    var enabled: Boolean = true
}

@InvokeArg
class MockMovementArgs {
    var speedMps: Double = 0.0
    var bearingDeg: Double = 0.0
}

@InvokeArg
class MockStepArgs {
    var bearingDeg: Double = 0.0
    var meters: Double = 0.0
}

@TauriPlugin
class AccountSessionPlugin(private val activity: Activity) : Plugin(activity) {
    init {
        AccountSessionLanguage.init(activity)
    }

    @Volatile
    private var lastDownloadedUrl: String? = null

    @Volatile
    private var lastDownloadedPath: String? = null

    @Volatile
    private var lastBackPressMs: Long = 0L

    @Volatile
    private var backCallbackInstalled: Boolean = false

    private val localNetPermSeq = AtomicInteger(0)

    override fun load(webView: WebView) {
        // Manager activity can show GeckoView install permission dialogs
        // when an extension is installed from the Me page.
        GeckoSpike.registerPromptActivity(activity)
        if (backCallbackInstalled) return
        val compActivity = activity as? ComponentActivity ?: return
        backCallbackInstalled = true
        activity.runOnUiThread {
            compActivity.onBackPressedDispatcher.addCallback(
                compActivity,
                object : OnBackPressedCallback(true) {
                    override fun handleOnBackPressed() {
                        webView.evaluateJavascript(
                            "(function(){ try { return typeof window.__maamHandleAndroidBack === 'function' ? Boolean(window.__maamHandleAndroidBack()) : false; } catch (_) { return false; } })()"
                        ) { result ->
                            if (result != "true") {
                                val now = SystemClock.elapsedRealtime()
                                if (lastBackPressMs > 0L && now - lastBackPressMs <= 2000L) {
                                    lastBackPressMs = 0L
                                    activity.moveTaskToBack(true)
                                } else {
                                    lastBackPressMs = now
                                    Toast.makeText(
                                        activity,
                                        AccountSessionLanguage.text("再按一次返回退出应用", "Press back again to exit"),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }
                }
            )
        }
    }


    // ---- GeckoView extensions: the single system shared by the Me
    // dialog and the account-browser puzzle panel. ----

    private fun geckoExtensionMeta(
        extension: org.mozilla.geckoview.WebExtension,
        sourceUrl: String? = null,
    ): JSObject {
        val meta = extension.metaData
        return JSObject().apply {
            put("id", extension.id)
            put("name", meta.name ?: extension.id)
            put("version", meta.version ?: "")
            put("description", meta.description ?: "")
            put("enabled", meta.enabled)
            put("manifestVersion", 0)
            put("contentScripts", JSArray())
            put("iconDataUrl", null as String?)
            // Conversion notes (dropped Chrome keys/permissions,
            // flattened importScripts, ...) recorded at install time.
            put("warnings", JSArray().apply {
                GeckoSpike.actionInfo(extension.id)
                    ?.conversionNotes
                    ?.forEach { put("Konversi Chrome: $it") }
            })
            put("installedAtMs", 0)
            put("chromeId", null as String?)
            put("sourceUrl", sourceUrl ?: meta.amoListingUrl ?: meta.downloadUrl)
            // GeckoView never reports a popup path; use the one
            // recorded from the manifest at install time or from
            // the moz-extension URL the popup actually loaded.
            // (This was hardcoded null before.)
            put("popupPath", GeckoSpike.popupPathFor(activity, extension.id))
            put("hasPopup", GeckoSpike.hasPopup(activity, extension.id))
            put(
                "optionsPath",
                meta.optionsPageUrl
                    ?: GeckoSpike.optionsPathFor(activity, extension.id),
            )
        }
    }

    @Command
    fun geckoListExtensions(invoke: Invoke) {
        GeckoSpike.registerPromptActivity(activity)
        GeckoSpike.installedExtensions(activity).accept({ extensions ->
            val items = JSArray()
            extensions?.forEach { items.put(geckoExtensionMeta(it)) }
            invoke.resolve(JSObject().apply { put("items", items) })
        }, { error -> invoke.reject(GeckoSpike.describeError(error)) })
    }

    @Command
    fun geckoInstallExtension(invoke: Invoke) {
        GeckoSpike.registerPromptActivity(activity)
        val args = invoke.parseArgs(GeckoInstallExtensionArgs::class.java)
        val onDone: (Result<org.mozilla.geckoview.WebExtension>) -> Unit = { result ->
            result.fold(
                onSuccess = { extension ->
                    invoke.resolve(JSObject().apply {
                        put("item", geckoExtensionMeta(extension, args.sourceUrl ?: args.url))
                    })
                },
                onFailure = { error -> invoke.reject(GeckoSpike.describeError(error)) },
            )
        }
        val path = args.path
        val url = args.url
        when {
            !path.isNullOrBlank() -> {
                val file = File(path)
                if (!file.isFile) {
                    invoke.reject("File ekstensi tidak ditemukan: $path")
                    return
                }
                if (file.name.endsWith(".xpi", ignoreCase = true)) {
                    GeckoSpike.installFromFile(activity, file, onDone)
                } else {
                    // Chrome package: explicit unsigned consent first.
                    activity.runOnUiThread {
                        androidx.appcompat.app.AlertDialog.Builder(activity)
                            .setTitle("Ekstensi Chrome belum ditandatangani Mozilla")
                            .setMessage(
                                "File ini akan dikonversi menjadi XPI unsigned dan dipasang " +
                                    "di GeckoView dengan mematikan sementara pemeriksaan tanda tangan. " +
                                    "Hanya lanjutkan bila kamu percaya sumbernya.",
                            )
                            .setPositiveButton("Saya paham, pasang") { _, _ ->
                                GeckoSpike.installFromFile(activity, file, onDone)
                            }
                            .setNegativeButton("Batal") { _, _ ->
                                invoke.reject("Instalasi dibatalkan")
                            }
                            .setOnCancelListener { invoke.reject("Instalasi dibatalkan") }
                            .show()
                    }
                }
            }
            !url.isNullOrBlank() -> GeckoSpike.installFromUrl(activity, url, onDone)
            else -> invoke.reject("URL atau file ekstensi kosong")
        }
    }

    @Command
    fun geckoSetExtensionEnabled(invoke: Invoke) {
        val args = invoke.parseArgs(GeckoExtensionIdArgs::class.java)
        GeckoSpike.setEnabled(activity, args.id, args.enabled) { result ->
            result.fold(
                onSuccess = { extension ->
                    invoke.resolve(JSObject().apply {
                        put("item", geckoExtensionMeta(extension))
                    })
                },
                onFailure = { error -> invoke.reject(GeckoSpike.describeError(error)) },
            )
        }
    }

    @Command
    fun geckoUninstallExtension(invoke: Invoke) {
        val args = invoke.parseArgs(GeckoExtensionIdArgs::class.java)
        GeckoSpike.uninstall(activity, args.id) { result ->
            result.fold(
                onSuccess = { invoke.resolve(JSObject()) },
                onFailure = { error -> invoke.reject(GeckoSpike.describeError(error)) },
            )
        }
    }

    @Command
    fun openDeveloperSettings(invoke: Invoke) {
        val opened = MockLocationManager.openDeveloperSettings(activity)
        invoke.resolve(JSObject().apply { put("opened", opened) })
    }

    @Command
    fun getMockLocationStatus(invoke: Invoke) {
        val status = MockLocationManager.status(activity)
        val providers = JSArray()
        status.providers.forEach { providers.put(it) }
        invoke.resolve(JSObject().apply {
            put("developerOptionsEnabled", status.developerOptionsEnabled)
            put("mockActive", status.mockActive)
            put("providers", providers)
            put("error", status.error)
            put("latitude", status.latitude)
            put("longitude", status.longitude)
            put("speedMps", status.speedMps)
            put("bearingDeg", status.bearingDeg)
            put("moving", status.moving)
        })
    }

    @Command
    fun setMockMovement(invoke: Invoke) {
        val args = invoke.parseArgs(MockMovementArgs::class.java)
        val error = MockLocationManager.setMovement(activity, args.speedMps, args.bearingDeg)
        val status = MockLocationManager.status(activity)
        val providers = JSArray()
        status.providers.forEach { providers.put(it) }
        invoke.resolve(JSObject().apply {
            put("developerOptionsEnabled", status.developerOptionsEnabled)
            put("mockActive", status.mockActive)
            put("providers", providers)
            put("error", error ?: status.error)
            put("latitude", status.latitude)
            put("longitude", status.longitude)
            put("speedMps", status.speedMps)
            put("bearingDeg", status.bearingDeg)
            put("moving", status.moving)
        })
    }

    @Command
    fun moveMockStep(invoke: Invoke) {
        val args = invoke.parseArgs(MockStepArgs::class.java)
        val error = MockLocationManager.moveStep(activity, args.bearingDeg, args.meters)
        val status = MockLocationManager.status(activity)
        val providers = JSArray()
        status.providers.forEach { providers.put(it) }
        invoke.resolve(JSObject().apply {
            put("developerOptionsEnabled", status.developerOptionsEnabled)
            put("mockActive", status.mockActive)
            put("providers", providers)
            put("error", error ?: status.error)
            put("latitude", status.latitude)
            put("longitude", status.longitude)
            put("speedMps", status.speedMps)
            put("bearingDeg", status.bearingDeg)
            put("moving", status.moving)
        })
    }

    @Command
    fun setMockLocation(invoke: Invoke) {
        val args = invoke.parseArgs(MockLocationArgs::class.java)
        if (!args.enabled) {
            MockLocationManager.stop(activity)
            val status = MockLocationManager.status(activity)
            invoke.resolve(JSObject().apply {
                put("developerOptionsEnabled", status.developerOptionsEnabled)
                put("mockActive", false)
                put("providers", JSArray())
                put("error", null as String?)
            })
            return
        }
        val error = MockLocationManager.start(
            activity,
            args.latitude,
            args.longitude,
            args.accuracyM.toFloat(),
        )
        val status = MockLocationManager.status(activity)
        val providers = JSArray()
        status.providers.forEach { providers.put(it) }
        invoke.resolve(JSObject().apply {
            put("developerOptionsEnabled", status.developerOptionsEnabled)
            put("mockActive", status.mockActive)
            put("providers", providers)
            put("error", error)
        })
    }

    @Command
    fun setUiLanguage(invoke: Invoke) {
        val args = invoke.parseArgs(UiLanguageArgs::class.java)
        AccountSessionLanguage.setEnglish(activity, args.english, args.language)
        invoke.resolve(JSObject())
    }

    @Command
    fun updateExtensions(invoke: Invoke) {
        val args = invoke.parseArgs(UpdateExtensionsArgs::class.java)
        activity.runOnUiThread {
            AccountSessionCoordinator.updateExtensionState(
                args.switchSeq,
                args.extensionScript,
                args.extensionPanelJson,
            )?.applyExtensionUpdate(args.extensionScript, args.extensionPanelJson)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun subscribeEvents(invoke: Invoke) {
        val args = invoke.parseArgs(SubscribeEventsArgs::class.java)
        AccountSessionCoordinator.setEventChannel(activity.applicationContext, args.channel)
        invoke.resolve(JSObject())
    }

    @Command
    fun checkCapabilities(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                val hasMultiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
                val profiles = JSArray()
                if (hasMultiProfile) {
                    for (name in ProfileStore.getInstance().allProfileNames) {
                        profiles.put(name)
                    }
                } else {
                    for (name in LegacyCookieVault.allProfileNames(activity)) {
                        profiles.put(name)
                    }
                }
                val ret = JSObject().apply {
                    put("multiProfileSupported", true)
                    put("profileNames", profiles)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("检测 Android WebView 能力异常", "Failed to check Android WebView capabilities"))
            }
        }
    }

    @Command
    fun openAccountSession(invoke: Invoke) {
        try {
            val args = invoke.parseArgs(OpenSessionArgs::class.java)
            activity.runOnUiThread {
                try {
                    val hasMultiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
                    if (hasMultiProfile) {
                        if (args.isColdStart) {
                            val allNames = ProfileStore.getInstance().allProfileNames
                            if (!allNames.contains(args.uuid)) {
                                invoke.reject(AccountSessionLanguage.text("已提交账号的 Profile 不存在", "Account profile does not exist"))
                                return@runOnUiThread
                            }
                        }
                    } else {
                        if (args.isColdStart && !LegacyCookieVault.allProfileNames(activity).contains(args.uuid)) {
                            invoke.reject(AccountSessionLanguage.text("已提交账号的 Profile 不存在", "Account profile does not exist"))
                            return@runOnUiThread
                        }
                        LegacyCookieVault.ensureProfile(activity, args.uuid)
                    }

                    val spec = AndroidAccountSessionSpec(
                        providerId = args.providerId,
                        providerName = args.providerName,
                        uuid = args.uuid,
                        alias = args.alias,
                        autoAlias = args.autoAlias,
                        entryUrl = args.entryUrl,
                        allowedHosts = args.allowedHosts.toList(),
                        timezone = args.timezone,
                        timezoneInitScript = args.timezoneInitScript,
                        proxyUrl = args.proxyUrl,
                        switchSeq = args.switchSeq,
                        viewInstanceId = args.viewInstanceId,
                        isColdStart = args.isColdStart,
                        desktopBridgeScript = args.desktopBridgeScript,
                        extensionScript = args.extensionScript,
                        extensionPanelJson = args.extensionPanelJson,
                        extensionsRoot = args.extensionsRoot,
                    )

                    // Register the spec first so the WebView fallback can
                    // open this same account if GeckoView fails to start.
                    val existing = AccountSessionCoordinator.beginSession(spec)
                    if (!AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                        invoke.reject(AccountSessionLanguage.text("切换请求已过期", "Switch request expired"))
                        return@runOnUiThread
                    }

                    // GeckoView is the account browser in the main APK:
                    // every account opens in GeckoAccountActivity with a
                    // per-account contextId for cookie/storage isolation.
                    // Any start failure falls through to the WebView
                    // browser below instead of leaving a blank screen.
                    try {
                        val geckoIntent = Intent(activity, GeckoAccountActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            putExtra("gecko_uuid", args.uuid)
                            putExtra("gecko_entry_url", args.entryUrl)
                            putExtra("gecko_alias", args.alias)
                            // Account browser parity with the WebView
                            // fallback: allowed hosts (external-link
                            // routing), fake-location/timezone/locale
                            // init script + structured config, and the
                            // per-account proxy.
                            putStringArrayListExtra(
                                "gecko_allowed_hosts",
                                ArrayList(args.allowedHosts.toList()),
                            )
                            putExtra("gecko_init_script", args.timezoneInitScript)
                            putExtra("gecko_fake_location_json", args.fakeLocationJson)
                            putExtra("gecko_timezone", args.timezone)
                            putExtra("gecko_proxy_url", args.proxyUrl)
                        }
                        activity.startActivity(geckoIntent)
                        invoke.resolve(JSObject())
                        return@runOnUiThread
                    } catch (t: Throwable) {
                        android.util.Log.e("MultiMuse", "GeckoView start failed, WebView fallback", t)
                    }
                    if (existing != null && !existing.isFinishing && !existing.isDestroyed) {
                        existing.bindSessionSpec(spec)
                    } else {
                        val intent = Intent(activity, AccountWebActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        activity.startActivity(intent)
                    }
                    invoke.resolve(JSObject())
                } catch (t: Throwable) {
                    val detail = t.message ?: t.javaClass.simpleName
                    invoke.reject(AccountSessionLanguage.text("打开账号会话失败: $detail", "Failed to open account session: $detail"))
                }
            }
        } catch (t: Throwable) {
            val detail = t.message ?: t.javaClass.simpleName
            invoke.reject(AccountSessionLanguage.text("打开账号会话失败: $detail", "Failed to open account session: $detail"))
        }
    }

    @Command
    fun updateAccountTitle(invoke: Invoke) {
        val args = invoke.parseArgs(UpdateTitleArgs::class.java)
        activity.runOnUiThread {
            AccountSessionCoordinator.markCommittedAndReveal(args.switchSeq, args.title)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun evalActiveWebviewJs(invoke: Invoke) {
        val args = invoke.parseArgs(EvalJsArgs::class.java)
        activity.runOnUiThread {
            AccountSessionCoordinator.currentActivityIfMatching(args.switchSeq)
                ?.evaluateMainWebViewJs(args.script)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun closeActiveSession(invoke: Invoke) {
        val args = invoke.parseArgs(CloseSessionArgs::class.java)
        activity.runOnUiThread {
            val previous = AccountSessionCoordinator.currentActiveSpec()
            val act = AccountSessionCoordinator.invalidateAndClose(args.switchSeq)
            act?.closeAndFinishFromManager(keepPage = previous != null && args.switchSeq > previous.switchSeq)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun deleteProfile(invoke: Invoke) {
        val args = invoke.parseArgs(DeleteProfileArgs::class.java)
        activity.runOnUiThread {
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    RecentAccountPages.discardProfile(args.uuid)
                    LegacyCookieVault.deleteProfile(activity, args.uuid)
                    invoke.resolve(JSObject())
                    return@runOnUiThread
                }
                if (AccountSessionCoordinator.isUuidActive(args.uuid)) {
                    invoke.reject(AccountSessionLanguage.text("目标 Profile 视图尚未销毁", "Target profile view is still active"))
                    return@runOnUiThread
                }
                RecentAccountPages.discardProfile(args.uuid)
                val store = ProfileStore.getInstance()
                if (store.allProfileNames.contains(args.uuid)) {
                    val deleted = store.deleteProfile(args.uuid)
                    if (!deleted) {
                        invoke.reject(AccountSessionLanguage.text("系统 Profile 正在被占用，待下次启动重试", "System profile is busy; retry after restart"))
                        return@runOnUiThread
                    }
                }
                invoke.resolve(JSObject())
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("删除 Android Profile 失败", "Failed to delete Android profile"))
            }
        }
    }

    @Command
    fun copyProfileCookie(invoke: Invoke) {
        val args = invoke.parseArgs(CopyProfileCookieArgs::class.java)
        activity.runOnUiThread {
            try {
                val cookies = if (!args.text.isNullOrEmpty()) {
                    args.text!!
                } else if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    LegacyCookieVault.getCookieForUrl(activity, args.uuid, args.url)
                } else {
                    ProfileStore.getInstance().getProfile(args.uuid)
                        ?.cookieManager?.getCookie(args.url)
                }
                if (cookies.isNullOrEmpty()) {
                    invoke.reject(AccountSessionLanguage.text("该账号暂无可复制的 Cookie，请先登录", "No cookies to copy yet. Please sign in first."))
                    return@runOnUiThread
                }
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                if (clipboard == null) {
                    invoke.reject(AccountSessionLanguage.text("无法写入系统剪贴板，请重试", "Failed to write to clipboard. Please retry."))
                    return@runOnUiThread
                }
                val clip = ClipData.newPlainText("Cookie", cookies)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setPrimaryClip(clip)
                invoke.resolve(JSObject())
            } catch (error: Exception) {
                invoke.reject(AccountSessionLanguage.text("复制 Cookie 失败，请稍后重试", "Failed to copy cookies. Please retry later."))
            }
        }
    }

    @Command
    fun importProfileCookies(invoke: Invoke) {
        val args = invoke.parseArgs(ImportProfileCookiesArgs::class.java)
        activity.runOnUiThread {
            try {
                val pairs = ArrayList<Pair<String, String>>()
                if (args.cookieSpecs.isNotEmpty()) {
                    for (spec in args.cookieSpecs) {
                        val name = spec.name.trim()
                        if (name.isEmpty()) continue
                        val rawDom = spec.domain.trim().lowercase()
                        val bareHost = rawDom.trimStart('.')
                        val targetUrl = if (bareHost.isNotEmpty() && !bareHost.contains('/') && !bareHost.contains(' ')) {
                            "https://$bareHost/"
                        } else {
                            args.url
                        }
                        val path = spec.path.ifBlank { "/" }
                        val maxAge = (spec.maxAgeSecs ?: 604800L).coerceIn(60L, 365L * 86400L)
                        val sb = StringBuilder()
                        sb.append(name).append('=').append(spec.value)
                        if (!name.startsWith("__Host-") && rawDom.startsWith(".")) {
                            sb.append("; Domain=").append(rawDom)
                        }
                        sb.append("; Path=").append(path)
                        sb.append("; Max-Age=").append(maxAge)
                        if (spec.secure) sb.append("; Secure")
                        if (spec.httpOnly) sb.append("; HttpOnly")
                        when (spec.sameSite?.trim()?.lowercase()) {
                            "lax" -> sb.append("; SameSite=Lax")
                            "strict" -> sb.append("; SameSite=Strict")
                            "none", "no_restriction" -> sb.append("; SameSite=None")
                        }
                        pairs.add(Pair(targetUrl, sb.toString()))
                    }
                } else {
                    for (header in args.cookies) {
                        if (header.isNotBlank()) {
                            val targetUrl = resolveCookieTargetUrl(header, args.url)
                            pairs.add(Pair(targetUrl, header))
                        }
                    }
                }
                if (pairs.isEmpty()) {
                    invoke.reject(AccountSessionLanguage.text("未生成可写入 Android 容器的 Cookie，请检查格式", "No valid cookies found for Android profile. Check format."))
                    return@runOnUiThread
                }
                RecentAccountPages.discardProfile(args.uuid)
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    LegacyCookieVault.setCookies(activity, args.uuid, pairs, args.clearHosts.toList()) {
                        invoke.resolve(JSObject())
                    }
                    return@runOnUiThread
                }
                val cookieManager = ProfileStore.getInstance().getOrCreateProfile(args.uuid).cookieManager
                cookieManager.setAcceptCookie(true)
                val clearOps = ArrayList<Pair<String, String>>()
                for (rawHost in args.clearHosts) {
                    val host = rawHost.trim().trimStart('.').lowercase()
                    if (host.isEmpty() || host.contains('/') || host.contains(' ')) continue
                    val hostUrl = "https://$host/"
                    val existing = cookieManager.getCookie(hostUrl)
                    if (!existing.isNullOrBlank()) {
                        for (part in existing.split(';')) {
                            val eq = part.indexOf('=')
                            if (eq <= 0) continue
                            val cname = part.substring(0, eq).trim()
                            if (cname.isEmpty()) continue
                            clearOps.add(Pair(hostUrl, "$cname=; Path=/; Max-Age=0"))
                            if (!cname.startsWith("__Host-")) {
                                clearOps.add(Pair(hostUrl, "$cname=; Domain=.$host; Path=/; Max-Age=0"))
                            }
                        }
                    }
                }
                val writeNewPairs = {
                    val remaining = AtomicInteger(pairs.size)
                    for ((targetUrl, header) in pairs) {
                        cookieManager.setCookie(targetUrl, header) {
                            if (remaining.decrementAndGet() == 0) {
                                cookieManager.flush()
                                invoke.resolve(JSObject())
                            }
                        }
                    }
                }
                if (clearOps.isEmpty()) {
                    writeNewPairs()
                } else {
                    val clearRemaining = AtomicInteger(clearOps.size)
                    for ((clearUrl, clearHeader) in clearOps) {
                        cookieManager.setCookie(clearUrl, clearHeader) {
                            if (clearRemaining.decrementAndGet() == 0) {
                                writeNewPairs()
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                invoke.reject(AccountSessionLanguage.text("导入 Cookie 失败，请检查格式后重试", "Failed to import cookies. Check format and retry."))
            }
        }
    }

    private fun resolveCookieTargetUrl(header: String, fallbackUrl: String): String {
        val parts = header.split(';')
        for (i in 1 until parts.size) {
            val kv = parts[i].trim()
            if (kv.startsWith("domain=", ignoreCase = true)) {
                val rawDomain = kv.substring(7).trim().trim('.', ' ', '"')
                if (rawDomain.isNotEmpty() && !rawDomain.contains('/') && !rawDomain.contains(' ')) {
                    return "https://$rawDomain/"
                }
            }
        }
        return fallbackUrl
    }

    @Command
    fun exportProfileCookies(invoke: Invoke) {
        val args = invoke.parseArgs(ExportProfileCookiesArgs::class.java)
        activity.runOnUiThread {
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    val ret = JSObject().apply {
                        put("cookies", LegacyCookieVault.exportCookies(activity, args.uuid, args.urls.toList(), args.allowedHosts.toList()))
                    }
                    invoke.resolve(ret)
                    return@runOnUiThread
                }
                val profileStore = ProfileStore.getInstance()
                val cookieManager = profileStore.getProfile(args.uuid)?.cookieManager
                    ?: if (profileStore.allProfileNames.contains(args.uuid)) {
                        profileStore.getOrCreateProfile(args.uuid).cookieManager
                    } else {
                        null
                    }
                val arr = JSArray()
                val allowedSet = args.allowedHosts
                    .map { it.trim().trimStart('.').lowercase() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                if (cookieManager != null) {
                    val seen = HashSet<String>()
                    for (rawUrl in args.urls) {
                        val u = rawUrl.trim()
                        if (u.isEmpty()) continue
                        val host = try {
                            Uri.parse(u).host?.lowercase()?.trimStart('.') ?: ""
                        } catch (_: Exception) {
                            ""
                        }
                        if (host.isEmpty()) continue
                        val rawCookie = cookieManager.getCookie(u) ?: continue
                        for (pair in rawCookie.split(';')) {
                            val trimmed = pair.trim()
                            val eqIdx = trimmed.indexOf('=')
                            if (eqIdx <= 0) continue
                            val name = trimmed.substring(0, eqIdx).trim()
                            val value = trimmed.substring(eqIdx + 1).trim()
                            if (name.isEmpty()) continue
                            val dedupKey = "$host|$name"
                            if (!seen.add(dedupKey)) continue
                            val exportedDomain = if (!name.startsWith("__Host-") && allowedSet.contains(host)) {
                                ".$host"
                            } else {
                                host
                            }
                            val item = JSObject().apply {
                                put("name", name)
                                put("value", value)
                                put("domain", exportedDomain)
                                put("path", "/")
                                put("secure", u.startsWith("https://", ignoreCase = true))
                                put("httpOnly", false)
                                put("maxAgeSecs", 604800L)
                            }
                            arr.put(item)
                        }
                    }
                }
                val ret = JSObject().apply {
                    put("cookies", arr)
                }
                invoke.resolve(ret)
            } catch (error: Exception) {
                invoke.reject(AccountSessionLanguage.text("导出 Cookie 失败，请稍后重试", "Failed to export cookies. Please retry later."))
            }
        }
    }

    @Command
    fun openExternalUrl(invoke: Invoke) {
        val args = invoke.parseArgs(OpenExternalUrlArgs::class.java)
        activity.runOnUiThread {
            try {
                val uri = Uri.parse(args.url)
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    invoke.reject(AccountSessionLanguage.text("仅允许打开 http/https 外部链接", "Only http/https external URLs are allowed"))
                    return@runOnUiThread
                }
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(intent)
                invoke.resolve(JSObject())
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("无法调用系统浏览器打开链接", "Failed to open URL in system browser"))
            }
        }
    }

    @Command
    fun openAuthTab(invoke: Invoke) {
        val args = invoke.parseArgs(OpenExternalUrlArgs::class.java)
        activity.runOnUiThread {
            try {
                val uri = Uri.parse(args.url)
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    invoke.reject(AccountSessionLanguage.text("仅允许打开 http/https 授权链接", "Only http/https authorization URLs are allowed"))
                    return@runOnUiThread
                }
                // Connector connect URLs bind to the Muse account signed
                // in inside the phone browser that opens them, not
                // automatically to the account in Multi Muse. Confirm
                // the same-account step before launching. Primary
                // sign-in URLs (the normal openAuthTab traffic) are not
                // connector-connect URLs and launch unchanged below.
                if (AccountSessionCoordinator.isConnectorConnectUrl(uri)) {
                    val slug = AccountSessionCoordinator.connectorSlugFor(uri)
                    val label = AccountSessionCoordinator.connectorLabelFor(slug)
                        .ifEmpty {
                            AccountSessionLanguage.textIdEn("Konektor", "Connector")
                        }
                    val alias = AccountSessionCoordinator.currentActiveSpec()
                        ?.alias?.trim().orEmpty()
                    val identity = AccountSessionLanguage.textIdEn(
                        "Email akun tujuan belum terdeteksi di sini" +
                            (if (alias.isNotEmpty()) " (akun: $alias)" else "") +
                            ". Cek emailnya di menu akun/profil saat membuka akun ini di Multi Muse; jangan tebak dari teks chat.",
                        "The target account email is not detected here" +
                            (if (alias.isNotEmpty()) " (account: $alias)" else "") +
                            ". Check it in the account/profile menu when opening this account in Multi Muse; do not guess it from chat text.",
                    )
                    AlertDialog.Builder(activity)
                        .setTitle(
                            AccountSessionLanguage.textIdEn(
                                "Hubungkan $label?",
                                "Connect $label?",
                            ),
                        )
                        .setMessage(
                            AccountSessionLanguage.textIdEn(
                                "Connector terhubung ke akun Muse yang login di browser HP / aplikasi yang membuka halaman connect — bukan otomatis ke akun ini.\n\n" +
                                    "$identity\n\n" +
                                    "Di browser HP pastikan login Muse dengan email yang sama, dan pilih akun Google / email yang sama saat diminta. " +
                                    "Satu langkah manual ini yang menentukan $label menempel ke akun yang benar.",
                                "The connector attaches to the Muse account signed in inside the phone browser / app that opens the connect page — not automatically to this account.\n\n" +
                                    "$identity\n\n" +
                                    "In the phone browser make sure Muse uses the same email, and pick the same Google account / email when asked. " +
                                    "This one manual step decides whether $label lands on the right account.",
                            ),
                        )
                        .setPositiveButton(
                            AccountSessionLanguage.textIdEn(
                                "Browser HP (disarankan)",
                                "Phone browser (recommended)"),
                        ) { _, _ -> launchAuthTab(invoke, uri) }
                        .setNeutralButton(
                            AccountSessionLanguage.textIdEn(
                                "Salin link connect", "Copy connect link"),
                        ) { _, _ ->
                            val clipboard = activity.getSystemService(
                                android.content.Context.CLIPBOARD_SERVICE)
                                as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(
                                android.content.ClipData.newPlainText(
                                    "connect-link", uri.toString()))
                            invoke.reject(
                                AccountSessionLanguage.textIdEn(
                                    "Link connect disalin — buka di browser HP yang login Muse dengan email yang sama. Untuk jalur di aplikasi ini, buka akunnya lalu tap Connect di sana.",
                                    "Connect link copied — open it in the phone browser signed in to Muse with the same email. For the in-app path, open the account and tap Connect there.",
                                ),
                            )
                        }
                        .setNegativeButton(
                            AccountSessionLanguage.textIdEn("Batal", "Cancel"),
                        ) { _, _ ->
                            invoke.reject(
                                AccountSessionLanguage.textIdEn(
                                    "Connect $label dibatalkan",
                                    "Connect $label cancelled",
                                ),
                            )
                        }
                        .setOnCancelListener {
                            invoke.reject(
                                AccountSessionLanguage.textIdEn(
                                    "Connect $label dibatalkan",
                                    "Connect $label cancelled",
                                ),
                            )
                        }
                        .show()
                    return@runOnUiThread
                }
                launchAuthTab(invoke, uri)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("无法打开授权弹窗", "Unable to open auth tab"))
            }
        }
    }

    /** Native-app-first, then Custom Tab, then plain browser intent. */
    private fun launchAuthTab(invoke: Invoke, uri: Uri) {
        activity.runOnUiThread {
            try {
                // Native provider app first when installed and it claims
                // this exact OAuth URL; otherwise Custom Tab below.
                if (AccountSessionCoordinator.tryOpenNativeAuthApp(activity, uri).label != null) {
                    invoke.resolve(JSObject())
                    return@runOnUiThread
                }
                val customTabPkg = runCatching {
                    CustomTabsClient.getPackageName(activity, null)
                }.getOrNull()
                val customTabsIntent = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                    .setInstantAppsEnabled(false)
                    .build()
                if (!customTabPkg.isNullOrBlank()) {
                    customTabsIntent.intent.`package` = customTabPkg
                }
                try {
                    customTabsIntent.launchUrl(activity, uri)
                } catch (_: Throwable) {
                    val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    }
                    activity.startActivity(fallback)
                }
                invoke.resolve(JSObject())
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("无法打开授权弹窗", "Unable to open auth tab"))
            }
        }
    }

    @Command
    fun fetchText(invoke: Invoke) {
        val args = invoke.parseArgs(FetchTextArgs::class.java)
        thread(name = "maam-update-fetch") {
            var conn: HttpURLConnection? = null
            try {
                conn = openHttpConnection(args.url, args.userAgent, args.accept, 20_000)
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var totalRead = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > 2 * 1024 * 1024) {
                                throw IllegalStateException(AccountSessionLanguage.text("响应内容过大", "Response body too large"))
                            }
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                } else {
                    ""
                }
                val ret = JSObject().apply {
                    put("status", status)
                    put("body", body)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("网络请求失败", "Network request failed"))
            } finally {
                conn?.disconnect()
            }
        }
    }

    @Command
    fun httpRequest(invoke: Invoke) {
        val args = invoke.parseArgs(HttpRequestArgs::class.java)
        thread(name = "maam-relay-http") {
            var conn: HttpURLConnection? = null
            try {
                val method = args.method.uppercase()
                if (method !in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")) {
                    throw IllegalArgumentException(AccountSessionLanguage.text("不支持的 HTTP 方法", "Unsupported HTTP method"))
                }
                val parsed = URL(args.url)
                val allowLocalHttp =
                    parsed.protocol.equals("http", ignoreCase = true) && isPrivateOrLocalHost(parsed.host ?: "")
                if (!parsed.protocol.equals("https", ignoreCase = true) && !allowLocalHttp) {
                    throw IllegalArgumentException(AccountSessionLanguage.text("仅允许 HTTPS 或局域网内网 WebDAV 地址", "Only HTTPS or private LAN HTTP URLs are allowed"))
                }
                conn = (parsed.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    requestMethod = method
                    useCaches = false
                    args.headers?.forEach { (k, v) ->
                        setRequestProperty(k, v)
                    }
                    if (args.body != null && (method == "POST" || method == "PUT" || method == "PATCH")) {
                        doOutput = true
                        val bytes = args.body!!.toByteArray(Charsets.UTF_8)
                        setFixedLengthStreamingMode(bytes.size)
                        outputStream.use { it.write(bytes) }
                    }
                }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var totalRead = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > 24 * 1024 * 1024) {
                                throw IllegalStateException(AccountSessionLanguage.text("响应内容过大", "Response body too large"))
                            }
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                } else {
                    ""
                }
                val ret = JSObject().apply {
                    put("status", status)
                    put("body", body)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("网络请求失败", "Network request failed"))
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower == "localhost" || lower.endsWith(".local") || lower == "127.0.0.1" || lower == "::1" || lower == "[::1]") {
            return true
        }
        val parts = lower.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) {
            return false
        }
        if (parts[0] == 10 || parts[0] == 127) return true
        if (parts[0] == 192 && parts[1] == 168) return true
        if (parts[0] == 172 && parts[1] in 16..31) return true
        if (parts[0] == 169 && parts[1] == 254) return true
        return false
    }

    @Command
    fun downloadAndInstallApk(invoke: Invoke) {
        val args = invoke.parseArgs(DownloadApkArgs::class.java)
        thread(name = "maam-update-apk") {
            var conn: HttpURLConnection? = null
            val rawName = args.filename.substringAfterLast('/').substringAfterLast('\\').trim()
            val safeName = rawName
                .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
                .trimStart('.')
                .ifEmpty { "update.apk" }
                .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
            val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            val targetFile = File(updatesDir, safeName)
            val partFile = File(updatesDir, "$safeName.part")
            val expectedSha = args.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

            try {
                val canReuse = targetFile.exists() && targetFile.length() > 0L && (
                    (expectedSha != null && computeSha256Hex(targetFile) == expectedSha) ||
                        (expectedSha == null && lastDownloadedUrl == args.url && lastDownloadedPath == targetFile.absolutePath)
                )

                if (!canReuse) {
                    AccountSessionCoordinator.emitUpdateProgress(
                        stage = "downloading",
                        downloaded = 0L,
                        total = null,
                        percent = 0,
                        message = AccountSessionLanguage.text("正在连接下载服务器...", "Connecting to download server…"),
                    )
                    conn = openHttpConnection(args.url, args.userAgent, null, 60_000)
                    val status = conn.responseCode
                    if (status !in 200..299) {
                        throw IllegalStateException(AccountSessionLanguage.text("下载更新包失败（HTTP $status）", "Failed to download update (HTTP $status)"))
                    }
                    val totalBytes = conn.contentLengthLong.takeIf { it > 0L }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var downloaded = 0L
                    var lastEmitTime = 0L
                    var lastEmitPercent = -1

                    if (partFile.exists()) {
                        partFile.delete()
                    }
                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                downloaded += n
                                val pct = totalBytes?.let { ((downloaded * 100L) / it).toInt().coerceIn(0, 100) }
                                val now = System.currentTimeMillis()
                                if (now - lastEmitTime >= 150L || (pct != null && pct != lastEmitPercent)) {
                                    lastEmitTime = now
                                    if (pct != null) lastEmitPercent = pct
                                    AccountSessionCoordinator.emitUpdateProgress(
                                        stage = "downloading",
                                        downloaded = downloaded,
                                        total = totalBytes,
                                        percent = pct,
                                        message = AccountSessionLanguage.text("正在下载安装包...", "Downloading installer…"),
                                    )
                                }
                            }
                            output.fd.sync()
                        }
                    }

                    AccountSessionCoordinator.emitUpdateProgress(
                        stage = "verifying",
                        downloaded = downloaded,
                        total = totalBytes,
                        percent = 100,
                        message = AccountSessionLanguage.text("正在校验安装包完整性...", "Verifying installer integrity…"),
                    )
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (expectedSha != null && actualSha != expectedSha) {
                        partFile.delete()
                        throw IllegalStateException(AccountSessionLanguage.text("安装包 SHA-256 校验失败，请重试", "Installer SHA-256 verification failed. Please retry."))
                    }

                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                    if (!partFile.renameTo(targetFile)) {
                        FileInputStream(partFile).use { input ->
                            FileOutputStream(targetFile).use { output ->
                                input.copyTo(output)
                                output.fd.sync()
                            }
                        }
                        partFile.delete()
                    }

                    updatesDir.listFiles()?.forEach { f ->
                        if (f.name != targetFile.name) {
                            f.delete()
                        }
                    }
                    lastDownloadedUrl = args.url
                    lastDownloadedPath = targetFile.absolutePath
                }

                activity.runOnUiThread {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
                            val permIntent = Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}"),
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            activity.startActivity(permIntent)
                            val msg = AccountSessionLanguage.text(
                                "请先开启“允许安装未知来源应用”，开启后返回再次点击安装",
                                "Enable \"Install unknown apps\" in settings, then return and tap Install again.",
                            )
                            AccountSessionCoordinator.emitUpdateProgress(
                                stage = "needs_permission",
                                downloaded = targetFile.length(),
                                total = targetFile.length(),
                                percent = 100,
                                message = msg,
                            )
                            val ret = JSObject().apply {
                                put("status", "needs_permission")
                                put("message", msg)
                            }
                            invoke.resolve(ret)
                            return@runOnUiThread
                        }

                        val apkUri = FileProvider.getUriForFile(
                            activity,
                            "${activity.packageName}.fileprovider",
                            targetFile,
                        )
                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(apkUri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(installIntent)
                        val msg = AccountSessionLanguage.text(
                            "已调起系统安装器，请按提示完成覆盖更新",
                            "System installer opened. Follow prompts to update.",
                        )
                        AccountSessionCoordinator.emitUpdateProgress(
                            stage = "ready",
                            downloaded = targetFile.length(),
                            total = targetFile.length(),
                            percent = 100,
                            message = msg,
                        )
                        val ret = JSObject().apply {
                            put("status", "installer_launched")
                            put("message", msg)
                        }
                        invoke.resolve(ret)
                    } catch (t: Throwable) {
                        val err = t.message ?: AccountSessionLanguage.text("调起系统安装器失败", "Failed to open system installer")
                        AccountSessionCoordinator.emitUpdateProgress("error", 0L, null, null, err)
                        invoke.reject(err)
                    }
                }
            } catch (t: Throwable) {
                if (partFile.exists()) {
                    partFile.delete()
                }
                val err = t.message ?: AccountSessionLanguage.text("下载更新包失败", "Failed to download update")
                AccountSessionCoordinator.emitUpdateProgress("error", 0L, null, null, err)
                invoke.reject(err)
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun openHttpConnection(
        rawUrl: String,
        userAgent: String,
        accept: String?,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        var currentUrl = URL(rawUrl)
        if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException(AccountSessionLanguage.text("仅允许 HTTPS 更新地址", "Only HTTPS update URLs are allowed"))
        }
        for (hop in 0 until 10) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                if (userAgent.isNotEmpty()) {
                    setRequestProperty("User-Agent", userAgent)
                }
                if (!accept.isNullOrEmpty()) {
                    setRequestProperty("Accept", accept)
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrEmpty()) {
                    throw IllegalStateException(AccountSessionLanguage.text("重定向缺少 Location 头", "Redirect missing Location header"))
                }
                val nextUrl = URL(currentUrl, location)
                if (!nextUrl.protocol.equals("https", ignoreCase = true)) {
                    throw IllegalStateException(AccountSessionLanguage.text("重定向到非 HTTPS 地址已被拒绝", "Redirect to non-HTTPS URL rejected"))
                }
                currentUrl = nextUrl
                continue
            }
            return conn
        }
        throw IllegalStateException(AccountSessionLanguage.text("网络重定向次数过多", "Too many network redirects"))
    }

    @Command
    fun saveDownload(invoke: Invoke) {
        val args = invoke.parseArgs(SaveDownloadArgs::class.java)
        val context = activity.applicationContext
        thread {
            try {
                val mediaCache = File(context.applicationInfo.dataDir, "media_cache").canonicalFile
                val staging = File(context.cacheDir, "download_staging").canonicalFile
                val source = File(args.source).canonicalFile
                require((source.parentFile == mediaCache || source.parentFile == staging) && source.isFile) {
                    AccountSessionLanguage.text("缓存文件不存在", "Cached file not found")
                }
                val saved = AndroidDownloads.save(context, args.filename, args.mimeType) { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                }
                val location = if (saved.publicDownloads) {
                    "Download/${saved.filename}"
                } else {
                    saved.directory?.resolve(saved.filename)?.absolutePath ?: saved.filename
                }
                invoke.resolve(JSObject().apply { put("location", location) })
            } catch (error: Exception) {
                invoke.reject(error.message ?: AccountSessionLanguage.text("保存文件失败", "Could not save file"))
            }
        }
    }

    @Command
    fun getDeviceIdentity(invoke: Invoke) {
        val context = activity.applicationContext
        val rawId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val deviceId = if (rawId.isNotEmpty() && !rawId.equals("9774d56d682e549c", ignoreCase = true)) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("diehao-dev-v1:android:$rawId".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            "dev_and_${digest.take(24)}"
        } else {
            ""
        }
        val manufacturer = (Build.MANUFACTURER ?: "").trim()
        val model = (Build.MODEL ?: "").trim()
        val rawName = when {
            manufacturer.isEmpty() -> model
            model.isEmpty() -> manufacturer
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }.trim()
        val deviceName = if (rawName.isNotEmpty()) {
            rawName.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        } else {
            "Android"
        }
        val ret = JSObject().apply {
            put("deviceId", deviceId)
            put("deviceName", deviceName)
        }
        invoke.resolve(ret)
    }

    @Command
    fun ensureLocalNetworkPermission(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < 37) {
            invoke.resolve(JSObject().apply { put("granted", true) })
            return
        }
        val permission = "android.permission.ACCESS_LOCAL_NETWORK"
        if (ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED) {
            invoke.resolve(JSObject().apply { put("granted", true) })
            return
        }
        val compActivity = activity as? ComponentActivity
        if (compActivity == null) {
            invoke.resolve(JSObject().apply { put("granted", false) })
            return
        }
        activity.runOnUiThread {
            try {
                val key = "maam_lan_perm_${localNetPermSeq.incrementAndGet()}"
                var launcher: ActivityResultLauncher<String>? = null
                launcher = compActivity.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    launcher?.unregister()
                    invoke.resolve(JSObject().apply { put("granted", granted) })
                }
                launcher.launch(permission)
            } catch (t: Throwable) {
                invoke.reject(
                    t.message ?: AccountSessionLanguage.text(
                        "请求本地网络权限失败",
                        "Failed to request local network permission",
                    ),
                )
            }
        }
    }

    @Command
    fun scanQrCode(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                QrScannerBridge.setCallback { content, cancelled, error ->
                    if (error != null) {
                        invoke.reject(error)
                    } else {
                        val ret = JSObject().apply {
                            put("content", content ?: "")
                            put("cancelled", cancelled)
                        }
                        invoke.resolve(ret)
                    }
                }
                val intent = Intent(activity, QrScannerActivity::class.java)
                activity.startActivity(intent)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: AccountSessionLanguage.text("无法打开扫码界面", "Could not open the QR scanner"))
            }
        }
    }

    private fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
