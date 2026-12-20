package com.hendra.musemultiapp

import android.content.Context
import android.content.Intent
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
    val extensionPanelJson: String? = null,
    val extensionsRoot: String? = null,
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
    // host, then redirect back to the provider callback.
    //
    // User-triggered connect/OAuth navigations are now handed to the phone's
    // system browser / Custom Tab (see AccountWebActivity.decideMainFrameOverride),
    // where the user's saved Google/GitHub accounts live. IMPORTANT binding
    // rule: the server attaches the finished connection to the Muse account
    // whose session cookie is present in the browser that opens the
    // agent.meta.ai/connectors/connect/* URL — NOT automatically to the
    // account whose WebView tapped Connect. If the phone browser is signed
    // in to Muse as a different account (or not signed in), the connection
    // lands on that other account and this account stays unconnected. That
    // is why AccountWebActivity shows a same-account confirmation before
    // launching and verifies the real status from the account page DOM
    // after return instead of assuming success. The system-browser cookie
    // jar itself never enters (and must never be copied into) the WebView.
    // These hosts stay *navigable* in-app only as the safe fallback for
    // gesture-less OAuth popups, whose opener/postMessage and cookie jar
    // must not be broken. Suffix-matched, https only.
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

    // Hosts whose whole purpose is sign-in/consent; any https path on them
    // is an auth flow, never ordinary browsing content.
    private val DEDICATED_AUTH_HOSTS: List<String> = listOf(
        "accounts.google.com", "accounts.youtube.com",
        "login.microsoftonline.com", "login.live.com", "login.microsoft.com",
        "appleid.apple.com", "idmsa.apple.com",
        "id.atlassian.com", "auth.atlassian.com",
        "accounts.spotify.com", "login.salesforce.com",
        "auth0.com", "okta.com", "onelogin.com", "pingidentity.com",
    )

    private val AUTH_PATH_MARKERS: List<String> = listOf(
        "/oauth", "/authorize", "/authorization", "/openid", "/saml",
        "/login", "/signin", "/sign-in", "/auth", "/connect", "/consent",
        "/sso", "/accountchooser", "/o/oauth2",
    )

    /**
     * The connector "Connect" entry point itself, e.g.
     * https://agent.meta.ai/connectors/connect/google-drive?... . This is
     * unambiguous connect intent even when it arrives without a user
     * gesture (async fetch + window.open, or a server redirect), so it is
     * always opened in the system browser / Custom Tab.
     */
    fun isConnectorConnectUrl(uri: Uri?): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        val metaHost = host == "meta.ai" || host.endsWith(".meta.ai") ||
            host == "muse.ai" || host.endsWith(".muse.ai")
        if (!metaHost) return false
        val path = uri.path?.lowercase().orEmpty()
        return path.startsWith("/connectors/connect/") ||
            path == "/connectors/connect" ||
            path.startsWith("/vault/connect/") ||
            path.contains("/connectors/connect/")
    }

    /**
     * Strong OAuth shape, narrower than [isOAuthFlowUrl]: a plain link to
     * github.com/<repo> or notion.so/<page> is an OAuth *host* but not an
     * auth flow and must not be treated as one. True for dedicated auth
     * hosts, OAuth hosts on an auth-looking path, and any host carrying
     * strong OAuth query markers (client_id+redirect_uri, response_type,
     * code_challenge, SAML...).
     */
    fun isStrongOAuthUrl(uri: Uri?): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) {
            return false
        }
        if (hostMatchesAny(uri, DEDICATED_AUTH_HOSTS)) return true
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
        // Segment-boundary match so /authors or /connectivity do not count.
        val authPath = AUTH_PATH_MARKERS.any { marker ->
            path == marker || path.startsWith("$marker/") ||
                path.contains("$marker/")
        }
        if (isOAuthHost(uri) && authPath) {
            return true
        }
        // Unknown SaaS IdP: auth-looking subdomain + auth-looking path.
        val host = uri.host?.lowercase() ?: return false
        val authSubdomain = host.startsWith("auth.") || host.startsWith("accounts.") ||
            host.startsWith("login.") || host.startsWith("sso.") ||
            host.startsWith("oauth.")
        return authSubdomain && authPath
    }

    /** URL that should open in the phone browser when user-triggered. */
    fun isExternalAuthUrl(uri: Uri?): Boolean =
        isConnectorConnectUrl(uri) || isStrongOAuthUrl(uri)

    // ---- Native app first for connect/OAuth -------------------------------
    // When a connect/OAuth URL targets a provider whose official app is
    // installed on the phone (X, GitHub, Facebook, ...), open that app
    // first via its verified Android App Link so authorization happens
    // where the user's account already lives. This is only attempted when
    // Android itself resolves the exact URL to that package (resolveActivity
    // with the package pinned): a connector entry URL on agent.meta.ai will
    // not resolve into the X app, so it correctly falls through to the
    // Custom Tab, whose redirect chain then reaches the provider. Opening
    // the native app never fabricates a connection — Connected status is
    // still decided server-side and read back by refresh-on-return.
    // Package visibility is declared in the manifest <queries> block;
    // without it Android 11+ hides these packages from us.
    data class NativeAuthApp(val label: String, val packages: List<String>)

    private val NATIVE_AUTH_APPS_BY_HOST: List<Pair<List<String>, NativeAuthApp>> = listOf(
        listOf("x.com", "twitter.com") to
            NativeAuthApp("X", listOf("com.twitter.android")),
        listOf("github.com") to
            NativeAuthApp("GitHub", listOf("com.github.android")),
        listOf("facebook.com") to
            NativeAuthApp("Facebook", listOf("com.facebook.katana")),
        listOf("instagram.com") to
            NativeAuthApp("Instagram", listOf("com.instagram.android")),
        listOf("accounts.spotify.com", "spotify.com") to
            NativeAuthApp("Spotify", listOf("com.spotify.music")),
        listOf("drive.google.com", "docs.google.com") to
            NativeAuthApp("Google Drive", listOf("com.google.android.apps.docs")),
        listOf("accounts.google.com", "myaccount.google.com") to
            NativeAuthApp(
                "Google",
                listOf("com.google.android.googlequicksearchbox", "com.google.android.gm"),
            ),
        listOf("login.microsoftonline.com", "login.live.com", "login.microsoft.com") to
            NativeAuthApp(
                "Microsoft",
                listOf("com.azure.authenticator", "com.microsoft.office.outlook"),
            ),
        listOf("notion.so", "notion.com") to
            NativeAuthApp("Notion", listOf("notion.id")),
        listOf("slack.com") to
            NativeAuthApp("Slack", listOf("com.Slack")),
        listOf("discord.com") to
            NativeAuthApp("Discord", listOf("com.discord")),
        listOf("linkedin.com") to
            NativeAuthApp("LinkedIn", listOf("com.linkedin.android")),
        listOf("dropbox.com") to
            NativeAuthApp("Dropbox", listOf("com.dropbox.android")),
        listOf("zoom.us") to
            NativeAuthApp("Zoom", listOf("us.zoom.videomeetings")),
        listOf("figma.com") to
            NativeAuthApp("Figma", listOf("com.figma.mirror")),
        listOf("canva.com") to
            NativeAuthApp("Canva", listOf("com.canva.editor")),
        listOf("airtable.com") to
            NativeAuthApp("Airtable", listOf("com.formagrid.airtable")),
        listOf("asana.com", "app.asana.com") to
            NativeAuthApp("Asana", listOf("com.asana.app")),
        listOf("todoist.com") to
            NativeAuthApp("Todoist", listOf("com.todoist")),
        listOf("trello.com") to
            NativeAuthApp("Trello", listOf("com.trello")),
        listOf("evernote.com") to
            NativeAuthApp("Evernote", listOf("com.evernote")),
        listOf("box.com", "account.box.com") to
            NativeAuthApp("Box", listOf("com.box.android")),
        listOf("clickup.com", "app.clickup.com") to
            NativeAuthApp("ClickUp", listOf("co.mangotechnologies.clickup")),
        listOf("monday.com", "auth.monday.com") to
            NativeAuthApp("monday.com", listOf("com.monday.monday")),
        listOf("linear.app") to
            NativeAuthApp("Linear", listOf("app.linear")),
        listOf("miro.com") to
            NativeAuthApp("Miro", listOf("com.realtimeboard")),
    )

    // Connector entry slugs (agent.meta.ai/connectors/connect/<slug>) mapped
    // to the same apps, so a known connector can at least be recognised;
    // the pinned-package resolve check below still decides whether the
    // entry URL itself can open in that app (usually it cannot, and the
    // Custom Tab redirect chain handles it, reaching the provider OAuth
    // page where the native attempt applies on the next hop we see).
    private val NATIVE_AUTH_APP_SLUGS: List<Pair<List<String>, String>> = listOf(
        listOf("x", "twitter") to "x.com",
        listOf("github") to "github.com",
        listOf("facebook") to "facebook.com",
        listOf("instagram") to "instagram.com",
        listOf("spotify") to "accounts.spotify.com",
        listOf("google-drive", "drive", "google-docs", "docs") to "drive.google.com",
        listOf("google", "gmail", "google-calendar", "calendar") to "accounts.google.com",
        listOf("microsoft", "outlook", "onedrive", "teams") to "login.microsoftonline.com",
        listOf("notion") to "notion.so",
        listOf("slack") to "slack.com",
        listOf("discord") to "discord.com",
        listOf("linkedin") to "linkedin.com",
        listOf("dropbox") to "dropbox.com",
        listOf("zoom") to "zoom.us",
        listOf("figma") to "figma.com",
        listOf("canva") to "canva.com",
        listOf("airtable") to "airtable.com",
        listOf("asana") to "asana.com",
        listOf("todoist") to "todoist.com",
        listOf("trello") to "trello.com",
        listOf("evernote") to "evernote.com",
        listOf("box") to "box.com",
        listOf("clickup") to "clickup.com",
        listOf("monday") to "monday.com",
        listOf("linear") to "linear.app",
        listOf("miro") to "miro.com",
    )

    /**
     * Native app candidate for a connect/OAuth URL, or null.
     * accounts.google.com is excluded: handing Google OAuth to the
     * Search/Gmail app hijacks the flow and loses the browser
     * account chooser the same-account step depends on. GitHub OAuth
     * paths are excluded for the same reason (the GitHub app does
     * not complete web OAuth authorize reliably); both go to the
     * Custom Tab / phone browser instead.
     */
    fun nativeAuthAppFor(uri: Uri?): NativeAuthApp? {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase() ?: return null
        if (host == "accounts.google.com" ||
            host.endsWith(".accounts.google.com")
        ) {
            return null
        }
        val path = uri.path?.lowercase().orEmpty()
        if ((host == "github.com" || host.endsWith(".github.com")) &&
            (path.startsWith("/login/oauth") || path.startsWith("/oauth"))
        ) {
            return null
        }
        for ((hosts, app) in NATIVE_AUTH_APPS_BY_HOST) {
            if (hosts.any { host == it || host.endsWith(".$it") }) return app
        }
        if (isConnectorConnectUrl(uri)) {
            val slug = uri.pathSegments.lastOrNull()?.lowercase().orEmpty()
            val mappedHost = NATIVE_AUTH_APP_SLUGS
                .firstOrNull { (slugs, _) -> slugs.any { slug == it || slug.startsWith("$it-") } }
                ?.second ?: return null
            if (mappedHost == "accounts.google.com" ||
                mappedHost == "github.com"
            ) {
                return null
            }
            return NATIVE_AUTH_APPS_BY_HOST
                .firstOrNull { (hosts, _) -> mappedHost in hosts }?.second
        }
        return null
    }

    /**
     * Try to open [uri] in its provider's installed native app. Returns the
     * app label when launched, null when no candidate app is installed, the
     * app does not claim this exact URL as an App Link, or launching fails —
     * the caller then falls back to the Custom Tab / phone browser.
     */
    /** Outcome of a native-app launch attempt, for diagnostics. */
    data class NativeAuthLaunch(
        val label: String?,
        val packageName: String?,
        val detail: String,
    )

    fun tryOpenNativeAuthApp(context: Context, uri: Uri): NativeAuthLaunch {
        val app = nativeAuthAppFor(uri)
            ?: return NativeAuthLaunch(null, null, "no-native-candidate")
        val pm = context.packageManager
        var lastDetail = "not-installed"
        for (pkg in app.packages) {
            val installed = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
            if (!installed) {
                lastDetail = "not-installed:$pkg"
                continue
            }
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                `package` = pkg
            }
            // Only hand the URL to the app when Android resolves this exact
            // URL into it; otherwise the app would open at its home screen
            // and the OAuth parameters would be lost.
            val resolves = runCatching {
                pm.resolveActivity(intent, 0)?.activityInfo?.packageName == pkg
            }.getOrDefault(false)
            if (!resolves) {
                lastDetail = "not-claimed:$pkg"
                continue
            }
            try {
                context.startActivity(intent)
                return NativeAuthLaunch(app.label, pkg, "launched:$pkg")
            } catch (t: Throwable) {
                lastDetail = "launch-failed:$pkg:" +
                    t.javaClass.simpleName
            }
        }
        return NativeAuthLaunch(null, null, lastDetail)
    }

    /**
     * True when a page URL looks like the connectors/vault/settings surface
     * a Connect tap comes from. Used to recognise async connect popups
     * whose user-gesture token already expired.
     */
    fun pageHintsConnectFlow(rawUrl: String?): Boolean {
        val path = rawUrl?.let { runCatching { Uri.parse(it).path }.getOrNull() }
            ?.lowercase().orEmpty()
        return path.contains("/connector") || path.contains("/vault") ||
            path.contains("/settings") || path.contains("/connect")
    }

    // ---- Connector identity from connect / callback URLs ------------------
    // The slug in agent.meta.ai/connectors/connect/<slug> (or
    // /vault/connect/<slug>) names the connector being connected. It is
    // recorded when the flow is launched and again from any deep-link
    // callback, so post-return verification checks that exact connector.

    private val CONNECTOR_LABELS: Map<String, String> = mapOf(
        "github" to "GitHub", "gitlab" to "GitLab", "bitbucket" to "Bitbucket",
        "gmail" to "Gmail", "google" to "Google",
        "google-drive" to "Google Drive", "drive" to "Google Drive",
        "google-docs" to "Google Docs", "google-calendar" to "Google Calendar",
        "calendar" to "Google Calendar",
        "microsoft" to "Microsoft", "outlook" to "Outlook",
        "onedrive" to "OneDrive", "teams" to "Microsoft Teams",
        "notion" to "Notion", "slack" to "Slack", "discord" to "Discord",
        "linkedin" to "LinkedIn", "facebook" to "Facebook",
        "instagram" to "Instagram", "x" to "X", "twitter" to "X",
        "spotify" to "Spotify", "dropbox" to "Dropbox", "zoom" to "Zoom",
        "figma" to "Figma", "canva" to "Canva", "airtable" to "Airtable",
        "asana" to "Asana", "todoist" to "Todoist", "trello" to "Trello",
        "evernote" to "Evernote", "box" to "Box", "clickup" to "ClickUp",
        "monday" to "monday.com", "linear" to "Linear", "miro" to "Miro",
        "atlassian" to "Atlassian", "jira" to "Jira",
        "confluence" to "Confluence", "salesforce" to "Salesforce",
        "hubspot" to "HubSpot", "stripe" to "Stripe",
        "supabase" to "Supabase", "vercel" to "Vercel", "netlify" to "Netlify",
        "apple" to "Apple",
    )

    // OAuth host -> connector slug, for flows intercepted at the provider
    // hop instead of the connect entry URL. Google/Microsoft stay generic:
    // the exact product (Gmail vs Drive) is only known from the slug.
    private val OAUTH_HOST_SLUGS: List<Pair<String, String>> = listOf(
        "github.com" to "github", "gitlab.com" to "gitlab",
        "bitbucket.org" to "bitbucket", "accounts.google.com" to "google",
        "login.microsoftonline.com" to "microsoft",
        "login.live.com" to "microsoft", "notion.so" to "notion",
        "notion.com" to "notion", "slack.com" to "slack",
        "discord.com" to "discord", "linkedin.com" to "linkedin",
        "facebook.com" to "facebook", "instagram.com" to "instagram",
        "accounts.spotify.com" to "spotify", "dropbox.com" to "dropbox",
        "zoom.us" to "zoom", "figma.com" to "figma", "canva.com" to "canva",
        "airtable.com" to "airtable", "asana.com" to "asana",
        "todoist.com" to "todoist", "trello.com" to "trello",
        "box.com" to "box", "clickup.com" to "clickup",
        "monday.com" to "monday", "linear.app" to "linear",
        "miro.com" to "miro", "atlassian.com" to "atlassian",
        "atlassian.net" to "atlassian", "salesforce.com" to "salesforce",
        "hubspot.com" to "hubspot", "x.com" to "x", "twitter.com" to "x",
    )

    /** Connector slug for a connect/OAuth URL, or "" when not recognisable. */
    fun connectorSlugFor(uri: Uri?): String {
        if (uri == null) return ""
        if (isConnectorConnectUrl(uri)) {
            val segments = uri.pathSegments.map { it.lowercase() }
            val connectIdx = segments.lastIndexOf("connect")
            val slug = segments.getOrNull(connectIdx + 1).orEmpty()
            if (slug.isNotEmpty()) return slug
        }
        val host = uri.host?.lowercase() ?: return ""
        return OAUTH_HOST_SLUGS
            .firstOrNull { (h, _) -> host == h || host.endsWith(".$h") }
            ?.second.orEmpty()
    }

    /**
     * Connector slug carried by a deep-link OAuth callback, when present:
     * .../connectors/connect/<slug>, .../connect/<slug>, or a
     * connector/provider/service query parameter. "" when the callback
     * does not name one (the launch-time slug then stays authoritative).
     */
    fun connectorSlugFromCallbackUrl(rawUrl: String?): String {
        val uri = rawUrl?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return ""
        val fromConnect = connectorSlugFor(uri)
        if (fromConnect.isNotEmpty() && isConnectorConnectUrl(uri)) {
            return fromConnect
        }
        val segments = uri.pathSegments.map { it.lowercase() }
        val connectIdx = segments.lastIndexOf("connect")
        val afterConnect = segments.getOrNull(connectIdx + 1).orEmpty()
        if (afterConnect.isNotEmpty() && afterConnect in CONNECTOR_LABELS) {
            return afterConnect
        }
        for (param in listOf("connector", "connector_slug", "provider", "service")) {
            val value = runCatching { uri.getQueryParameter(param) }
                .getOrNull()?.trim()?.lowercase().orEmpty()
            if (value in CONNECTOR_LABELS) return value
        }
        return ""
    }

    /** Human label for a connector slug ("google-drive" -> "Google Drive"). */
    fun connectorLabelFor(slug: String): String {
        val clean = slug.trim().lowercase()
        if (clean.isEmpty()) return ""
        CONNECTOR_LABELS[clean]?.let { return it }
        return clean.split('-', '_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { it.uppercaseChar() }
            }
    }

    /**
     * Lowercase page-text terms that identify this connector's card/row on
     * the connectors page, most specific first. Used only to read the
     * status the server rendered for this account — never to fabricate it.
     */
    fun connectorSearchTerms(slug: String, label: String): List<String> {
        val terms = LinkedHashSet<String>()
        if (label.isNotBlank()) terms.add(label.lowercase())
        val spaced = slug.trim().lowercase().replace('-', ' ').replace('_', ' ')
        if (spaced.isNotBlank()) terms.add(spaced)
        // Narrow on purpose: generic "google"/"microsoft" must not
        // match a different product's card (Gmail vs Drive vs
        // Calendar) and report a false Connected. Only exact label /
        // spaced slug, plus unambiguous aliases.
        when (slug.trim().lowercase()) {
            "gmail" -> terms.add("google mail")
            "x", "twitter" -> terms.add("twitter")
        }
        return terms.filter { it.length >= 3 }
    }

    // ---- Pending external-auth return -------------------------------------
    // Recorded before launching the Custom Tab / system browser so that
    // returning to the app (onResume, deep-link callback, or even after the
    // process was killed while the browser was in front) refreshes the
    // originating account page exactly once and the server-side Connected
    // status becomes visible. The account session/cookies are untouched.

    data class PendingExternalAuth(
        val uuid: String,
        val returnUrl: String,
        val authHost: String,
        val launchedAtMs: Long,
        // Connector being connected (slug from the connect URL, e.g.
        // "github" / "gmail"), so return verification knows exactly which
        // connector's status to read back. Empty when unknown (plain OAuth
        // hop with no recognisable connector).
        val connectorSlug: String = "",
        val connectorLabel: String = "",
    )

    private const val EXT_AUTH_UUID_KEY = "pending_ext_auth_uuid"
    private const val EXT_AUTH_RETURN_URL_KEY = "pending_ext_auth_return_url"
    private const val EXT_AUTH_HOST_KEY = "pending_ext_auth_host"
    private const val EXT_AUTH_TS_KEY = "pending_ext_auth_ts"
    private const val EXT_AUTH_SLUG_KEY = "pending_ext_auth_connector_slug"
    private const val EXT_AUTH_LABEL_KEY = "pending_ext_auth_connector_label"
    private const val EXT_AUTH_TTL_MS = 30 * 60 * 1000L

    // Pending records are per account uuid (plus a legacy single-slot
    // record read for migration), written with commit() so process
    // death in the phone browser cannot lose them, and kept armed
    // until Connected is confirmed, the user cancels, or TTL expiry.
    private fun pendingKey(base: String, uuid: String) = base + "_" + uuid

    fun savePendingExternalAuth(context: Context, pending: PendingExternalAuth) {
        context.applicationContext
            .getSharedPreferences(OAUTH_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(pendingKey(EXT_AUTH_UUID_KEY, pending.uuid), pending.uuid)
            .putString(
                pendingKey(EXT_AUTH_RETURN_URL_KEY, pending.uuid),
                pending.returnUrl)
            .putString(
                pendingKey(EXT_AUTH_HOST_KEY, pending.uuid), pending.authHost)
            .putLong(
                pendingKey(EXT_AUTH_TS_KEY, pending.uuid), pending.launchedAtMs)
            .putString(
                pendingKey(EXT_AUTH_SLUG_KEY, pending.uuid),
                pending.connectorSlug)
            .putString(
                pendingKey(EXT_AUTH_LABEL_KEY, pending.uuid),
                pending.connectorLabel)
            // Legacy slot kept in sync for older readers.
            .putString(EXT_AUTH_UUID_KEY, pending.uuid)
            .putString(EXT_AUTH_RETURN_URL_KEY, pending.returnUrl)
            .putString(EXT_AUTH_HOST_KEY, pending.authHost)
            .putLong(EXT_AUTH_TS_KEY, pending.launchedAtMs)
            .putString(EXT_AUTH_SLUG_KEY, pending.connectorSlug)
            .putString(EXT_AUTH_LABEL_KEY, pending.connectorLabel)
            .commit()
    }

    fun loadPendingExternalAuth(
        context: Context,
        uuid: String? = null,
    ): PendingExternalAuth? {
        val prefs = context.applicationContext
            .getSharedPreferences(OAUTH_PREFS_NAME, Context.MODE_PRIVATE)
        fun read(keyUuid: String?): PendingExternalAuth? {
            val suffix = if (keyUuid.isNullOrEmpty()) "" else "_$keyUuid"
            val storedUuid = prefs.getString(
                EXT_AUTH_UUID_KEY + suffix, null)?.trim().orEmpty()
            val ts = prefs.getLong(EXT_AUTH_TS_KEY + suffix, 0L)
            if (storedUuid.isEmpty() || ts <= 0L) return null
            if (!keyUuid.isNullOrEmpty() && storedUuid != keyUuid) return null
            if (System.currentTimeMillis() - ts > EXT_AUTH_TTL_MS) {
                clearPendingExternalAuth(context, storedUuid)
                return null
            }
            return PendingExternalAuth(
                uuid = storedUuid,
                returnUrl = prefs.getString(
                    EXT_AUTH_RETURN_URL_KEY + suffix, null).orEmpty(),
                authHost = prefs.getString(
                    EXT_AUTH_HOST_KEY + suffix, null).orEmpty(),
                launchedAtMs = ts,
                connectorSlug = prefs.getString(
                    EXT_AUTH_SLUG_KEY + suffix, null).orEmpty(),
                connectorLabel = prefs.getString(
                    EXT_AUTH_LABEL_KEY + suffix, null).orEmpty(),
            )
        }
        if (!uuid.isNullOrEmpty()) {
            read(uuid)?.let { return it }
            // Legacy single slot only counts for its own account.
            return read(null)?.takeIf { it.uuid == uuid }
        }
        return read(null)
    }

    fun clearPendingExternalAuth(context: Context, uuid: String? = null) {
        val prefs = context.applicationContext
            .getSharedPreferences(OAUTH_PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (!uuid.isNullOrEmpty()) {
            for (base in listOf(
                EXT_AUTH_UUID_KEY, EXT_AUTH_RETURN_URL_KEY,
                EXT_AUTH_HOST_KEY, EXT_AUTH_TS_KEY,
                EXT_AUTH_SLUG_KEY, EXT_AUTH_LABEL_KEY,
            )) {
                editor.remove(pendingKey(base, uuid))
            }
            // Clear the legacy slot only when it belongs to this
            // account; never wipe another account's pending return.
            if (prefs.getString(EXT_AUTH_UUID_KEY, null) == uuid) {
                for (base in listOf(
                    EXT_AUTH_UUID_KEY, EXT_AUTH_RETURN_URL_KEY,
                    EXT_AUTH_HOST_KEY, EXT_AUTH_TS_KEY,
                    EXT_AUTH_SLUG_KEY, EXT_AUTH_LABEL_KEY,
                )) {
                    editor.remove(base)
                }
            }
        } else {
            for (base in listOf(
                EXT_AUTH_UUID_KEY, EXT_AUTH_RETURN_URL_KEY,
                EXT_AUTH_HOST_KEY, EXT_AUTH_TS_KEY,
                EXT_AUTH_SLUG_KEY, EXT_AUTH_LABEL_KEY,
            )) {
                editor.remove(base)
            }
        }
        editor.commit()
    }

    // Per-account connector diagnostics text (sanitized by the caller:
    // slug, host/path templates, detection source, masked identity;
    // never credentials, query strings, or tokens).
    fun saveConnectorDiagnostics(context: Context, uuid: String, text: String) {
        context.applicationContext
            .getSharedPreferences(OAUTH_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("connector_diag_$uuid", text.take(6000))
            .commit()
    }

    fun loadConnectorDiagnostics(context: Context, uuid: String): String =
        context.applicationContext
            .getSharedPreferences(OAUTH_PREFS_NAME, Context.MODE_PRIVATE)
            .getString("connector_diag_$uuid", null).orEmpty()

    /**
     * Deep-link OAuth callback landed: bring the originating account page
     * back to the front (instead of the account list, which would clear it
     * off the stack) and arm its refresh-on-return. Returns false when no
     * account page is alive, so the caller falls back to the launcher.
     */
    fun bringAccountActivityToFrontForOAuthReturn(
        context: Context,
        connectorSlug: String = "",
    ): Boolean {
        // Account browser is GeckoView now; its activity is not the
        // WebView activityRef below. Returning there first prevents the
        // OAuth callback falling through to the launcher/main menu.
        if (GeckoSpike.bringAccountBrowserToFront(context)) return true
        val activity = synchronized(lock) { activityRef?.get() } ?: return false
        if (activity.isFinishing || activity.isDestroyed) return false
        activity.markExternalAuthReturned(connectorSlug)
        return runCatching {
            context.startActivity(
                Intent(context, AccountWebActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                },
            )
            true
        }.getOrDefault(false)
    }

    fun emitExternalAuthReturned(
        spec: AndroidAccountSessionSpec,
        authHost: String,
        connectorSlug: String = "",
    ) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return
        val obj = JSObject().apply {
            put("kind", "externalAuthReturned")
            put("providerId", spec.providerId)
            put("uuid", spec.uuid)
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            if (authHost.isNotEmpty()) put("authHost", authHost)
            if (connectorSlug.isNotEmpty()) put("connectorSlug", connectorSlug)
        }
        runCatching { ch.send(obj) }
    }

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

    /** Puzzle-panel toggle -> Rust persists + rebuilds + pushes back. */
    fun emitExtensionToggleRequested(
        spec: AndroidAccountSessionSpec,
        extensionId: String,
        enabled: Boolean,
    ) {
        val ch = synchronized(lock) {
            if (!isCurrent(spec.switchSeq, spec.viewInstanceId)) return
            eventChannel
        } ?: return
        val obj = JSObject().apply {
            put("kind", "extensionToggleRequested")
            put("switchSeq", spec.switchSeq)
            put("viewInstanceId", spec.viewInstanceId)
            put("extensionId", extensionId)
            put("enabled", enabled)
        }
        runCatching { ch.send(obj) }
    }

    /**
     * Rust pushed a rebuilt extension runtime/panel after a toggle: keep
     * the stored spec copies in sync (activity recreate must not resurrect
     * the stale script) and return the live activity to apply it.
     */
    fun updateExtensionState(
        switchSeq: Long,
        extensionScript: String?,
        extensionPanelJson: String,
    ): AccountWebActivity? {
        synchronized(lock) {
            val cur = activeSpec ?: return null
            if (latestSwitchSeq != switchSeq || cur.switchSeq != switchSeq) return null
            activeSpec = cur.copy(
                extensionScript = extensionScript,
                extensionPanelJson = extensionPanelJson,
            )
            committedSpec?.takeIf { it.switchSeq == switchSeq }?.let { committed ->
                committedSpec = committed.copy(
                    extensionScript = extensionScript,
                    extensionPanelJson = extensionPanelJson,
                )
            }
            return activityRef?.get()
        }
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
