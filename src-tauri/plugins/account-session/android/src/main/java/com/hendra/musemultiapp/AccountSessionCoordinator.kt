package com.hendra.musemultiapp

import android.content.Context
import android.net.Uri
import app.tauri.plugin.Channel
import app.tauri.plugin.JSObject
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

data class AndroidAccountSessionSpec(
    val providerId: String,
    val providerName: String,
    val uuid: String,
    val alias: String,
    val autoAlias: Boolean,
    val entryUrl: String,
    val allowedHosts: List<String>,
    val timezone: String? = null,
    val timezoneInitScript: String? = null,
    val proxyUrl: String? = null,
    val switchSeq: Long,
    val viewInstanceId: Long,
    val isColdStart: Boolean,
    val desktopBridgeScript: String? = null,
    val extensionScript: String? = null,
)

object AccountSessionCoordinator {
    private val lock = Any()
    private val localViewBump = AtomicLong(1_000_000L)

    private const val OAUTH_PREFS_NAME = "maam_oauth_prefs"
    private const val OAUTH_PENDING_URL_KEY = "pending_oauth_callback_url"
    private const val OAUTH_PENDING_TS_KEY = "pending_oauth_callback_ts"
    private const val OAUTH_TTL_MS = 10 * 60 * 1000L

    @Volatile
    private var pluginInitialized: Boolean = false
    private var eventChannel: Channel? = null
    private var pendingOAuthCallbackUrl: String? = null
    private var latestSwitchSeq: Long = 0L
    private var activeSpec: AndroidAccountSessionSpec? = null
    private var committedSpec: AndroidAccountSessionSpec? = null
    private var activityRef: WeakReference<AccountWebActivity>? = null

    private fun savePendingOAuthPrefs(context: Context, url: String?) {
        val prefs = context.applicationContext.getSharedPreferences(OAUTH_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (url.isNullOrEmpty()) {
                remove(OAUTH_PENDING_URL_KEY)
                remove(OAUTH_PENDING_TS_KEY)
            } else {
                putString(OAUTH_PENDING_URL_KEY, url)
                putLong(OAUTH_PENDING_TS_KEY, System.currentTimeMillis())
            }
        }.apply()
    }

    private fun loadPendingOAuthPrefs(context: Context): String? {
        val prefs = context.applicationContext.getSharedPreferences(OAUTH_PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(OAUTH_PENDING_URL_KEY, null)?.trim()
        val ts = prefs.getLong(OAUTH_PENDING_TS_KEY, 0L)
        if (url.isNullOrEmpty() || (ts > 0L && System.currentTimeMillis() - ts > OAUTH_TTL_MS)) {
            savePendingOAuthPrefs(context, null)
            return null
        }
        return url
    }

    fun setEventChannel(context: Context, channel: Channel) {
        val queuedUrl: String?
        synchronized(lock) {
            pluginInitialized = true
            eventChannel = channel
            val memUrl = pendingOAuthCallbackUrl
            pendingOAuthCallbackUrl = null
            queuedUrl = if (!memUrl.isNullOrEmpty()) memUrl else loadPendingOAuthPrefs(context)
        }
        if (!queuedUrl.isNullOrEmpty()) {
            val sent = runCatching {
                channel.send(
                    JSObject().apply {
                        put("kind", "oauthCallback")
                        put("url", queuedUrl)
                    },
                )
            }.isSuccess
            if (sent) {
                savePendingOAuthPrefs(context, null)
            } else {
                synchronized(lock) {
                    if (pendingOAuthCallbackUrl.isNullOrEmpty()) {
                        pendingOAuthCallbackUrl = queuedUrl
                    }
                }
            }
        }
    }

    fun attachActivity(activity: AccountWebActivity) {
        synchronized(lock) {
            activityRef = WeakReference(activity)
        }
    }

    fun detachActivity(activity: AccountWebActivity) {
        synchronized(lock) {
            if (activityRef?.get() === activity) {
                activityRef = null
            }
        }
    }

    fun beginSession(spec: AndroidAccountSessionSpec): AccountWebActivity? {
        synchronized(lock) {
            if (spec.switchSeq < latestSwitchSeq) return null
            latestSwitchSeq = spec.switchSeq
            activeSpec = spec
            return activityRef?.get()
        }
    }

    fun currentActiveSpec(): AndroidAccountSessionSpec? {
        synchronized(lock) {
            return activeSpec
        }
    }

    fun currentActivityIfMatching(switchSeq: Long): AccountWebActivity? {
        synchronized(lock) {
            val cur = activeSpec
            if (cur == null || latestSwitchSeq != switchSeq || cur.switchSeq != switchSeq) {
                return null
            }
            return activityRef?.get()
        }
    }

    fun recoverSpecOnActivityRecreate(): AndroidAccountSessionSpec? {
        synchronized(lock) {
            if (!pluginInitialized) {
                return null
            }
            val base = committedSpec ?: return null
            if (latestSwitchSeq != base.switchSeq) {
                emitRecreateRequestedLocked(latestSwitchSeq)
                return null
            }
            val refreshed = base.copy(viewInstanceId = localViewBump.incrementAndGet())
            activeSpec = refreshed
            committedSpec = refreshed
            return refreshed
        }
    }

    fun isCurrent(switchSeq: Long, viewInstanceId: Long): Boolean {
        synchronized(lock) {
            val cur = activeSpec ?: return false
            return latestSwitchSeq == switchSeq &&
                cur.switchSeq == switchSeq &&
                cur.viewInstanceId == viewInstanceId
        }
    }

    fun markCommittedAndReveal(switchSeq: Long, title: String) {
        val targetActivity: AccountWebActivity?
        val specSnapshot: AndroidAccountSessionSpec?
        synchronized(lock) {
            val cur = activeSpec
            if (cur == null || latestSwitchSeq != switchSeq || cur.switchSeq != switchSeq) {
                return
            }
            committedSpec = cur
            specSnapshot = cur
            targetActivity = activityRef?.get()
        }
        if (specSnapshot != null) {
            targetActivity?.revealCommittedSession(
                specSnapshot.switchSeq,
                specSnapshot.viewInstanceId,
                title,
            )
        }
    }

    fun invalidateAndClose(nextSeq: Long): AccountWebActivity? {
        synchronized(lock) {
            if (nextSeq < latestSwitchSeq) return null
            latestSwitchSeq = nextSeq
            activeSpec = null
            return activityRef?.get()
        }
    }

    fun isUuidActive(uuid: String): Boolean {
        synchronized(lock) {
            return activeSpec?.uuid == uuid
        }
    }

    fun hostMatchesAllowed(uri: Uri?, allowedHosts: List<String>): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        if (allowedHosts.any { it == "*" }) {
            return true
        }
        return allowedHosts.any { allowed ->
            val clean = allowed.lowercase()
            host == clean || host.endsWith(".$clean")
        }
    }

    fun isGoogleOAuthHost(uri: Uri?): Boolean {
        if (uri == null) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "accounts.google.com" || host.endsWith(".accounts.google.com")
    }

    // Connector "Connect" flows (Google Drive, GitHub, Microsoft, Notion, ...)
    // leave the provider's allowedHosts and land on the third party's OAuth
    // host, then redirect back to the provider callback. Those hosts must be
    // navigable inside the per-account WebView profile, otherwise the callback
    // completes in a different cookie jar (system browser) and the account
    // never sees the connection. Suffix-matched, https only.
    val OAUTH_HOSTS: List<String> = listOf(
        // Google (Drive/Gmail/Calendar connect + sign-in)
        "accounts.google.com", "myaccount.google.com", "accounts.youtube.com",
        "drive.google.com", "docs.google.com", "oauth2.googleapis.com",
        // GitHub / GitLab / Bitbucket
        "github.com", "api.github.com", "gitlab.com", "bitbucket.org",
        // Microsoft
        "login.microsoftonline.com", "login.live.com", "login.microsoft.com",
        "account.microsoft.com", "account.live.com",
        // Apple
        "appleid.apple.com", "idmsa.apple.com",
        // Common connector providers
        "notion.so", "notion.com", "api.notion.com",
        "slack.com", "api.slack.com",
        "dropbox.com", "api.dropboxapi.com",
        "box.com", "account.box.com",
        "atlassian.com", "atlassian.net", "id.atlassian.com", "auth.atlassian.com",
        "linear.app", "figma.com", "canva.com", "airtable.com",
        "asana.com", "app.asana.com", "monday.com", "auth.monday.com",
        "clickup.com", "app.clickup.com", "todoist.com",
        "discord.com", "linkedin.com", "www.linkedin.com",
        "accounts.spotify.com", "zoom.us", "hubspot.com", "app.hubspot.com",
        "salesforce.com", "login.salesforce.com", "test.salesforce.com",
        "stripe.com", "checkout.stripe.com", "connect.stripe.com",
        "evernote.com", "trello.com", "miro.com", "webflow.com",
        "supabase.com", "supabase.co", "vercel.com", "netlify.com",
        "auth0.com", "okta.com", "onelogin.com", "pingidentity.com",
        "facebook.com", "instagram.com", "x.com", "twitter.com",
    )

    // Mirrors EMBEDDED_WIDGET_HOSTS in providers.rs (captcha / payment widgets
    // that legitimately appear as top-level hops inside auth flows).
    private val EMBEDDED_WIDGET_HOSTS: List<String> = listOf(
        "challenges.cloudflare.com", "turnstile.cloudflare.com",
        "hcaptcha.com", "recaptcha.net", "recaptcha.google.com",
        "gstatic.com", "fbsbx.com", "arkoselabs.com", "funcaptcha.com",
        "friendlycaptcha.com", "geetest.com", "captcha-delivery.com",
        "firebaseapp.com", "stripe.com", "stripecdn.com",
    )

    // Link shims wrap the real destination in ?u= / ?url=. Unwrap before
    // classifying so a chat link is judged by its target, not the shim.
    private val LINK_SHIM_HOSTS: List<String> = listOf(
        "l.meta.ai", "l.facebook.com", "lm.facebook.com", "l.instagram.com",
    )

    fun hostMatchesAny(uri: Uri?, hosts: List<String>): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        return hosts.any { allowed ->
            val clean = allowed.lowercase()
            host == clean || host.endsWith(".$clean")
        }
    }

    fun isOAuthHost(uri: Uri?): Boolean = hostMatchesAny(uri, OAUTH_HOSTS)

    fun isEmbeddedWidgetHost(uri: Uri?): Boolean {
        if (hostMatchesAny(uri, EMBEDDED_WIDGET_HOSTS)) return true
        val host = uri?.host?.lowercase() ?: return false
        return (host == "www.google.com" || host == "google.com") &&
            uri.path.orEmpty().startsWith("/recaptcha")
    }

    /**
     * True when a URL looks like an OAuth/OIDC/SAML authorization request even
     * on a host we do not know (unknown SaaS connector). Requires strong
     * markers so an ordinary chat link to e.g. example.com/login is not
     * mistaken for an auth flow.
     */
    fun isOAuthFlowUrl(uri: Uri?): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        if (isOAuthHost(uri)) return true
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path?.lowercase().orEmpty()
        val params = runCatching { uri.queryParameterNames }.getOrDefault(emptySet())
            .map { it.lowercase() }.toSet()
        if ("response_type" in params || "code_challenge" in params ||
            "samlrequest" in params || "samlresponse" in params
        ) {
            return true
        }
        if ("client_id" in params && ("redirect_uri" in params || "scope" in params)) {
            return true
        }
        if (path.contains("/oauth") || path.contains("/openid") ||
            path.contains("/saml") || path.endsWith("/authorize")
        ) {
            return true
        }
        val authSubdomain = host.startsWith("auth.") || host.startsWith("accounts.") ||
            host.startsWith("login.") || host.startsWith("sso.") ||
            host.startsWith("oauth.") || host.startsWith("connect.")
        return authSubdomain &&
            (path.contains("auth") || path.contains("login") ||
                path.contains("authorize") || path.contains("connect") ||
                "client_id" in params || "redirect_uri" in params)
    }

    /** Hosts that may load as a top-level page inside the account WebView. */
    fun isAccountNavigable(uri: Uri?, allowedHosts: List<String>): Boolean =
        hostMatchesAllowed(uri, allowedHosts) || isOAuthHost(uri) ||
            isEmbeddedWidgetHost(uri)

    /** Returns the wrapped destination for known link shims, else null. */
    fun unwrapLinkShim(uri: Uri?): Uri? {
        if (uri == null) return null
        val host = uri.host?.lowercase() ?: return null
        if (host !in LINK_SHIM_HOSTS) return null
        val target = uri.getQueryParameter("u") ?: uri.getQueryParameter("url")
            ?: return null
        val parsed = runCatching { Uri.parse(target) }.getOrNull() ?: return null
        val scheme = parsed.scheme?.lowercase()
        return if (scheme == "https" || scheme == "http") parsed else null
    }

    fun emitPageCommitVisible(spec: AndroidAccountSessionSpec, url: String) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "pageCommitVisible")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("url", url)
        }
        ch.send(obj)
    }

    fun emitIdentityDetected(
        spec: AndroidAccountSessionSpec,
        identity: String,
        avatarUrl: String?,
        quotaText: String?,
        quotaPercent: Int?,
        quotaDetailJson: String?,
    ) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            if (identity.isNotEmpty() && activeSpec?.autoAlias == true) {
                activeSpec = activeSpec?.copy(autoAlias = false, alias = identity)
                committedSpec = committedSpec?.copy(autoAlias = false, alias = identity)
            }
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "identityDetected")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("identity", identity)
            if (!avatarUrl.isNullOrEmpty()) put("avatarUrl", avatarUrl)
            if (!quotaText.isNullOrEmpty()) put("quotaText", quotaText)
            if (quotaPercent != null) put("quotaPercent", quotaPercent)
            if (!quotaDetailJson.isNullOrEmpty()) put("quotaDetailJson", quotaDetailJson)
        }
        ch.send(obj)
    }

    fun emitSessionFailed(switchSeq: Long, viewInstanceId: Long, reason: String) {
        val ch = synchronized(lock) {
            if (activeSpec?.switchSeq == switchSeq && activeSpec?.viewInstanceId == viewInstanceId) {
                activeSpec = null
            }
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "sessionFailed")
            put("switchSeq", switchSeq)
            put("viewInstanceId", viewInstanceId)
            put("reason", reason)
        }
        ch.send(obj)
    }

    fun emitActivityClosed(switchSeq: Long, viewInstanceId: Long) {
        val ch = synchronized(lock) {
            if (activeSpec?.switchSeq == switchSeq && activeSpec?.viewInstanceId == viewInstanceId) {
                activeSpec = null
            }
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "activityClosed")
            put("switchSeq", switchSeq)
            put("viewInstanceId", viewInstanceId)
        }
        ch.send(obj)
    }

    fun emitExternalAuthUnavailable(switchSeq: Long, viewInstanceId: Long, reason: String, url: String? = null) {
        val ch = synchronized(lock) {
            if (!isCurrent(switchSeq, viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "externalAuthUnavailable")
            put("switchSeq", switchSeq)
            put("viewInstanceId", viewInstanceId)
            put("reason", reason)
            if (!url.isNullOrEmpty()) put("url", url)
        }
        ch.send(obj)
    }

    fun emitOAuthCallback(context: Context, url: String) {
        if (url.isBlank()) return
        val ch = synchronized(lock) {
            val existing = eventChannel
            if (existing == null) {
                pendingOAuthCallbackUrl = url
                savePendingOAuthPrefs(context, url)
            }
            existing
        } ?: return
        val sent = runCatching {
            ch.send(
                JSObject().apply {
                    put("kind", "oauthCallback")
                    put("url", url)
                },
            )
        }.isSuccess
        if (!sent) {
            synchronized(lock) {
                pendingOAuthCallbackUrl = url
            }
            savePendingOAuthPrefs(context, url)
        }
    }

    private fun emitRecreateRequestedLocked(previousSwitchSeq: Long) {
        val ch = eventChannel ?: return
        val obj = JSObject().apply {
            put("kind", "recreateRequested")
            put("previousSwitchSeq", previousSwitchSeq)
        }
        ch.send(obj)
    }

    fun emitUpdateProgress(
        stage: String,
        downloaded: Long,
        total: Long?,
        percent: Int?,
        message: String,
    ) {
        val ch = synchronized(lock) { eventChannel } ?: return
        val obj = JSObject().apply {
            put("kind", "updateProgress")
            put("stage", stage)
            put("downloaded", downloaded)
            if (total != null) put("total", total)
            if (percent != null) put("percent", percent)
            put("message", message)
        }
        ch.send(obj)
    }

    fun emitSessionLoggedOut(spec: AndroidAccountSessionSpec) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "sessionLoggedOut")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
        }
        ch.send(obj)
    }

    fun emitDesktopActionRequested(
        spec: AndroidAccountSessionSpec,
        requestId: String,
        rawJson: String,
        approvedByUser: Boolean,
    ) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return

        val obj = JSObject().apply {
            put("kind", "desktopActionRequested")
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("requestId", requestId)
            put("rawJson", rawJson)
            put("approvedByUser", approvedByUser)
        }
        ch.send(obj)
    }
}
