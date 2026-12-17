package com.ayashii.kuro.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ayashii.kuro.R
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ayashii.kuro.data.auth.AuthManager
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.Typography
import java.io.ByteArrayInputStream

/* Exact hosts the sign-in flow may navigate to. This used to be a suffix
   allowlist (any *.google.com / *.googleusercontent.com / *.gstatic.com),
   which includes user-content hosts; a page there could run script in the
   login WebView and reach the JS bridge / completion path. Subresources
   (avatars, scripts from gstatic) are not main-frame navigations and are
   unaffected. accounts.youtube.com is required: Google's sign-in sets
   YouTube cookies through it (RotateCookiesPage). */
private val TRUSTED_LOGIN_HOSTS = setOf(
    "accounts.google.com",
    "myaccount.google.com",
    "consent.google.com",
    "www.google.com",
    "google.com",
    "accounts.youtube.com",
    "consent.youtube.com",
    "music.youtube.com",
    "www.youtube.com",
    "m.youtube.com",
    "youtube.com"
)

private fun parseHttpsHost(url: String?): String? {
    if (url.isNullOrBlank()) return null
    return try {
        val uri = Uri.parse(url)
        if (uri.scheme?.lowercase() != "https") return null
        uri.host?.lowercase()?.trimEnd('.')
    } catch (_: Exception) {
        null
    }
}

private fun isTrustedGoogleAuthHost(url: String?): Boolean =
    parseHttpsHost(url) in TRUSTED_LOGIN_HOSTS

/* about:blank is the page the client itself loads when it blocks an
   untrusted main-frame navigation, so it must always be allowed or the
   block would loop. It renders nothing and has no origin. */
private fun isAllowedLoginMainFrameUrl(url: String?): Boolean =
    url?.trim()?.equals("about:blank", ignoreCase = true) == true ||
        isTrustedGoogleAuthHost(url)

/* Login completes only on the exact YouTube Music host over https, never
   on a URL that merely contains the string somewhere. */
private fun isMusicYouTubeHost(url: String?): Boolean =
    parseHttpsHost(url) == "music.youtube.com"

private fun isInitialSignInEntryUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return true
    if (parseHttpsHost(url) != "accounts.google.com") return false
    val path = try {
        Uri.parse(url).path?.lowercase().orEmpty()
    } catch (_: Exception) {
        ""
    }
    return path.startsWith("/servicelogin") ||
        path.startsWith("/v3/signin/identifier") ||
        path.startsWith("/signin/v2/identifier")
}

/* Run-3 #41: only cookie names the authenticated InnerTube API
   actually needs may be adopted from the WebView jar. The jar is
   shared with every subframe/subresource the sign-in flow loaded, so
   a less-trusted *.youtube.com response could otherwise toss extra
   Domain=youtube.com cookies into the harvested session. Rotation
   cookies the API itself sets later still merge through
   AuthManager.mergeResponseCookies, which validates host, Domain
   and Path per response; they do not need to be harvested here.
   CookieManager.getCookie exposes no Domain/Path attributes, so
   host-only vs domain-wide cannot be distinguished at harvest time;
   merging the music.youtube.com jar last (see extractAndFinalizeLogin)
   is what gives the exact sign-in host precedence over www/m. */
private val LOGIN_COOKIE_ALLOWLIST = setOf(
    /* Identity (mirrors AuthManager's identity set). */
    "SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID",
    "SID", "__Secure-1PSID", "__Secure-3PSID",
    "HSID", "SSID", "APISID", "LOGIN_INFO",
    /* Session rotation / continuity. */
    "SIDCC", "__Secure-1PSIDCC", "__Secure-3PSIDCC",
    "__Secure-1PSIDTS", "__Secure-3PSIDTS",
    /* Preferences / visitor state the API reads. */
    "PREF", "YSC", "VISITOR_INFO1_LIVE", "VISITOR_PRIVACY_METADATA",
    "DEVICE_INFO", "GPS", "__Secure-YEC", "CONSENT", "SOCS"
)

/* A single genuine cookie value is far below this; an oversized one
   is dropped instead of letting it inflate the jar past
   AuthManager's total-length cap and reject the whole login. */
private const val MAX_LOGIN_COOKIE_VALUE_LENGTH = 8192

private fun mergeCookieStrings(vararg cookieParts: String?): String {
    val map = LinkedHashMap<String, String>()
    for (part in cookieParts) {
        if (part.isNullOrBlank()) continue
        part.split(";").forEach { raw ->
            val trimmed = raw.trim()
            val idx = trimmed.indexOf("=")
            if (idx > 0) {
                val k = trimmed.substring(0, idx).trim()
                val v = trimmed.substring(idx + 1).trim()
                if (k in LOGIN_COOKIE_ALLOWLIST &&
                    v.isNotEmpty() &&
                    v.length <= MAX_LOGIN_COOKIE_VALUE_LENGTH
                ) {
                    map[k] = v
                }
            }
        }
    }
    return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

private fun hasSapisidCookie(cookies: String): Boolean =
    cookies.split(";").any {
        when (it.substringBefore("=").trim()) {
            "SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID" -> true
            else -> false
        }
    }

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginWebViewDialog(
    onDismiss: () -> Unit,
    onLoginSuccess: () -> Unit
) {
    var webViewInstance by remember { mutableStateOf<WebView?>(null) }
    var canNavigateBack by remember { mutableStateOf(false) }
    val pageProgressState = remember { mutableFloatStateOf(0f) }
    var pageProgress by pageProgressState
    val isLoadingState = remember { mutableStateOf(true) }
    var isLoading by isLoadingState
    /* Spinner tengah hanya bergantung boolean ini: tick progress yang
       tidak melintasi ambang 0.2 tidak lagi me-recompose dialog.
       LinearProgressIndicator tetap membaca pageProgress di lambda
       progress-nya (fase draw). */
    val showCenterSpinner by remember {
        derivedStateOf { isLoadingState.value && pageProgressState.floatValue < 0.2f }
    }
    var hasCompletedLogin by remember { mutableStateOf(false) }
    var loginError by remember { mutableStateOf<String?>(null) }
    var isDisposed by remember { mutableStateOf(false) }
    var pendingCheckRunnable by remember { mutableStateOf<Runnable?>(null) }
    val colors = KuroAppTheme.colors

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            isDisposed = true
            val wv = webViewInstance
            pendingCheckRunnable?.let { wv?.removeCallbacks(it) }
            pendingCheckRunnable = null
            if (wv != null) {
                wv.stopLoading()
                /* The login WebView shares the app-wide WebView profile:
                   DOM storage/database, form data, history, and cookies
                   left behind here would be readable by Google origins
                   in the next account's sign-in (audit run-2 #55). The
                   harvested session already lives in AuthManager by the
                   time this runs, so clearing the WebView jar cannot
                   log the new account out. */
                runCatching { wv.clearHistory() }
                runCatching { wv.clearFormData() }
                runCatching { WebStorage.getInstance().deleteAllData() }
                runCatching {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                }
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.destroy()
            }
            webViewInstance = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = true
        )
    ) {
        BackHandler {
            val view = webViewInstance
            val currentUrl = view?.url
            if (view != null && canNavigateBack && view.canGoBack() && !isInitialSignInEntryUrl(currentUrl)) {
                view.goBack()
                canNavigateBack = view.canGoBack() && !isInitialSignInEntryUrl(view.url)
            } else {
                onDismiss()
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .background(colors.card)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = colors.textPrimary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.login_youtube_title),
                        style = Typography.titleMedium,
                        color = colors.textPrimary
                    )
                    Text(
                        text = stringResource(R.string.login_youtube_sub),
                        style = Typography.bodyMedium,
                        color = colors.textMuted
                    )
                }
                IconButton(onClick = { webViewInstance?.reload() }) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh",
                        tint = colors.textSecondary
                    )
                }
            }

            /* Run-3 #24: shown when AuthManager rejects the harvested
               session; the dialog stays open instead of reporting a
               success that never happened. Hardcoded for now because
               this change is scoped to this file; move to strings.xml
               with the next string pass. */
            loginError?.let { error ->
                Text(
                    text = error,
                    style = Typography.bodyMedium,
                    color = colors.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.card)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }

            if (isLoading) {
                LinearProgressIndicator(
                    progress = { pageProgress },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = colors.textPrimary,
                    trackColor = colors.border
                )
            } else {
                Spacer(modifier = Modifier.height(2.dp))
            }

            val hostContext = androidx.compose.ui.platform.LocalView.current.context
            Box(modifier = Modifier.fillMaxSize()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = {
                        WebView(hostContext).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )

                            val cookieManager = CookieManager.getInstance()
                            cookieManager.setAcceptCookie(true)
                            cookieManager.setAcceptThirdPartyCookies(this, true)
                            /* Clear any previous account's DOM
                               storage/database, form data, and history
                               before the sign-in page can read them
                               (audit run-2 #55); cookies are cleared
                               with an awaited callback just before the
                               initial load below (#56). */
                            runCatching { WebStorage.getInstance().deleteAllData() }
                            runCatching { clearFormData() }
                            runCatching { clearHistory() }

                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                databaseEnabled = true
                                allowFileAccess = false
                                allowContentAccess = false
                                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                safeBrowsingEnabled = true
                                setSupportZoom(true)
                                builtInZoomControls = true
                                displayZoomControls = false
                                val deviceModel = android.os.Build.MODEL.ifBlank { "Android Device" }
                                val osVersion = android.os.Build.VERSION.RELEASE.ifBlank { "14" }
                                userAgentString = "Mozilla/5.0 (Linux; Android $osVersion; $deviceModel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
                            }

                            /* No JavaScript bridge is exposed to the login
                               page: any script in any frame could call it
                               with no origin check, and it wrote profile
                               data onto whichever account was current.
                               Profile data is read from the
                               evaluateJavascript result below instead and
                               handed to handleLoginSuccess together with
                               the cookies, so it is bound to the new
                               session by construction. */

                            /* Only the fixed YouTube cookie jars are read
                               (never the current page's jar), filtered to
                               LOGIN_COOKIE_ALLOWLIST, and the
                               music.youtube.com jar is merged last so it
                               wins over www/m instead of being overridden
                               by them (run-3 #41). */
                            fun harvestLoginCookies(): String {
                                cookieManager.flush()
                                return mergeCookieStrings(
                                    cookieManager.getCookie("https://m.youtube.com"),
                                    cookieManager.getCookie("https://www.youtube.com"),
                                    cookieManager.getCookie("https://music.youtube.com")
                                )
                            }

                            fun extractAndFinalizeLogin(view: WebView?, currentUrl: String) {
                                /* Run-3 #42: revalidate against disposal
                                   and the WebView's actual current page,
                                   not just the URL captured when the
                                   delayed check was scheduled. The page
                                   may have navigated (consent, 2FA,
                                   redirect) or the user may have
                                   cancelled in between. */
                                if (hasCompletedLogin || isDisposed) return
                                if (!isMusicYouTubeHost(currentUrl)) return
                                val webView = view ?: return
                                if (!isMusicYouTubeHost(webView.url)) return
                                val cookies = harvestLoginCookies()
                                if (!hasSapisidCookie(cookies)) {
                                    /* Not signed in yet (still in the
                                       Google flow, 2FA or consent):
                                       keep waiting for a later page. */
                                    return
                                }

                                /* Mark completion before evaluating so a
                                   second trigger cannot race this one;
                                   reset only on a handled failure below. */
                                hasCompletedLogin = true
                                loginError = null
                                webView.evaluateJavascript(
                                    """
                                    (() => {
                                        try {
                                            let avatar = '';
                                            let name = '';
                                            let email = '';
                                            let authUser = '0';
                                            let pageId = '';
                                            const imgs = document.querySelectorAll("#avatar-btn img, ytmusic-settings-button img, img.yt-spec-avatar-shape__image, img.yt-img-shadow, img#img, img[src*='googleusercontent.com'], img[src*='ggpht.com']");
                                            for (let i = 0; i < imgs.length; i++) {
                                                const src = imgs[i].src || imgs[i].getAttribute('src') || '';
                                                if (src && (src.includes('googleusercontent.com') || src.includes('ggpht.com'))) {
                                                    avatar = src;
                                                    break;
                                                }
                                            }
                                            if (window.ytcfg && typeof window.ytcfg.get === 'function') {
                                                name = window.ytcfg.get('USER_NAME') || window.ytcfg.get('ACCOUNT_NAME') || '';
                                                const idx = window.ytcfg.get('SESSION_INDEX');
                                                if (idx !== undefined && idx !== null && String(idx).length > 0) {
                                                    authUser = String(idx);
                                                }
                                                pageId = window.ytcfg.get('DELEGATED_SESSION_ID') || '';
                                            }
                                            if (!name) {
                                                const nameEl = document.querySelector("div[aria-label*='Google Account:'], button[aria-label*='Google Account:'], [aria-label*='Akun Google:']");
                                                if (nameEl) {
                                                    const rawLabel = (nameEl.getAttribute('aria-label') || '')
                                                        .replace('Google Account:', '')
                                                        .replace('Akun Google:', '')
                                                        .trim();
                                                    const parenIdx = rawLabel.indexOf('(');
                                                    if (parenIdx > 0) {
                                                        name = rawLabel.substring(0, parenIdx).trim();
                                                        const closeIdx = rawLabel.indexOf(')', parenIdx);
                                                        if (closeIdx > parenIdx) {
                                                            email = rawLabel.substring(parenIdx + 1, closeIdx).trim();
                                                        }
                                                    } else {
                                                        name = rawLabel;
                                                    }
                                                }
                                            }
                                            return JSON.stringify({
                                                avatar: avatar || '',
                                                name: name || '',
                                                email: email || '',
                                                authUser: authUser || '0',
                                                pageId: pageId || ''
                                            });
                                        } catch(e) {
                                            return '{}';
                                        }
                                    })()
                                    """.trimIndent()
                                ) { evalResult ->
                                    /* Run-3 #42: the page may have moved
                                       or the dialog may have been
                                       cancelled while the script ran.
                                       Profile data from a page that is no
                                       longer music.youtube.com must not
                                       be bound to the harvested cookies,
                                       and a cancelled login must not
                                       complete. */
                                    if (isDisposed) return@evaluateJavascript
                                    if (!isMusicYouTubeHost(webView.url)) {
                                        hasCompletedLogin = false
                                        return@evaluateJavascript
                                    }
                                    /* Re-harvest so the cookies handed
                                       over are the ones current at
                                       completion, matching the page the
                                       profile was just read from. If the
                                       identity cookie is gone now, do
                                       not resurrect the earlier capture. */
                                    val freshCookies = harvestLoginCookies()
                                    if (!hasSapisidCookie(freshCookies)) {
                                        hasCompletedLogin = false
                                        loginError = "Sign-in could not be completed. Please try again."
                                        return@evaluateJavascript
                                    }
                                    var extractedName = ""
                                    var extractedAvatar = ""
                                    var extractedEmail = ""
                                    var extractedAuthUser = "0"
                                    var extractedPageId = ""
                                    try {
                                        if (!evalResult.isNullOrBlank() && evalResult != "null") {
                                            val unescaped = org.json.JSONTokener(evalResult).nextValue().toString()
                                            val json = org.json.JSONObject(unescaped)
                                            extractedName = json.optString("name", "")
                                            extractedAvatar = json.optString("avatar", "")
                                            extractedEmail = json.optString("email", "")
                                            extractedAuthUser = json.optString("authUser", "0")
                                            extractedPageId = json.optString("pageId", "")
                                        }
                                    } catch (_: Exception) {}

                                    /* Run-3 #24: only report success when
                                       AuthManager actually accepted the
                                       session. On rejection the previous
                                       account is still active, so keep
                                       the dialog open with an error and
                                       allow another attempt. */
                                    val accepted = AuthManager.getInstance().handleLoginSuccess(
                                        cookie = freshCookies,
                                        initialName = extractedName,
                                        initialAvatar = extractedAvatar,
                                        initialEmail = extractedEmail,
                                        authUser = extractedAuthUser,
                                        pageId = extractedPageId
                                    )
                                    if (accepted) {
                                        onLoginSuccess()
                                        onDismiss()
                                    } else {
                                        hasCompletedLogin = false
                                        loginError = "Sign-in could not be saved. Please try again."
                                    }
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                /* shouldOverrideUrlLoading alone is not
                                   enough: WebView does not re-invoke it for
                                   server-side redirect targets or POST
                                   navigations, so an allowlisted redirector
                                   (e.g. youtube.com/redirect) could land an
                                   external page inside this credential
                                   dialog. The exact-host allowlist is
                                   therefore re-checked on the final
                                   main-frame URL at every stage below.
                                   Subresources/subframes are untouched, so
                                   gstatic scripts and consent iframes in
                                   the real Google flow still load. */
                                private fun blockUntrustedMainFrame(view: WebView?, url: String?): Boolean {
                                    if (isAllowedLoginMainFrameUrl(url)) return false
                                    view?.stopLoading()
                                    view?.loadUrl("about:blank")
                                    isLoading = false
                                    return true
                                }

                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val targetUrl = request?.url?.toString()
                                    return !isAllowedLoginMainFrameUrl(targetUrl)
                                }

                                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                    if (request?.isForMainFrame != true) return null
                                    if (isAllowedLoginMainFrameUrl(request.url?.toString())) return null
                                    /* Empty body: the redirect/POST target
                                       never renders in the dialog. */
                                    return WebResourceResponse(
                                        "text/plain",
                                        "utf-8",
                                        ByteArrayInputStream(ByteArray(0))
                                    )
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    if (blockUntrustedMainFrame(view, url)) return
                                    isLoading = true
                                    canNavigateBack = view?.canGoBack() == true && !isInitialSignInEntryUrl(url)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    isLoading = false
                                    if (blockUntrustedMainFrame(view, url)) return
                                    canNavigateBack = view?.canGoBack() == true && !isInitialSignInEntryUrl(url)
                                    val currentUrl = url ?: ""
                                    extractAndFinalizeLogin(view, currentUrl)
                                }

                                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                    super.doUpdateVisitedHistory(view, url, isReload)
                                    val currentUrl = url ?: ""
                                    if (blockUntrustedMainFrame(view, currentUrl)) return
                                    canNavigateBack = view?.canGoBack() == true && !isInitialSignInEntryUrl(currentUrl)
                                    if (isMusicYouTubeHost(currentUrl) && !isDisposed) {
                                        pendingCheckRunnable?.let { view?.removeCallbacks(it) }
                                        val r = Runnable {
                                            if (!isDisposed && !hasCompletedLogin) {
                                                extractAndFinalizeLogin(view, currentUrl)
                                            }
                                        }
                                        pendingCheckRunnable = r
                                        view?.postDelayed(r, 650L)
                                    }
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    pageProgress = newProgress / 100f
                                }
                            }

                            webViewInstance = this
                            /* Await the cookie clear before issuing the
                               passive sign-in load: fire-and-forget
                               deletion could let the previous account's
                               cookies attach to ServiceLogin and silently
                               re-adopt that session, or land late and
                               wipe the new sign-in's cookies (audit
                               run-2 #56). The callback is posted back to
                               the UI thread and skipped if the dialog
                               was dismissed meanwhile. */
                            val loginWebView = this
                            cookieManager.removeAllCookies {
                                loginWebView.post {
                                    if (!isDisposed && webViewInstance === loginWebView) {
                                        cookieManager.flush()
                                        loginWebView.loadUrl("https://accounts.google.com/ServiceLogin?service=youtube&passive=true&continue=https%3A%2F%2Fmusic.youtube.com%2F")
                                    }
                                }
                            }
                        }
                    }
                )

                if (showCenterSpinner) {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center).size(36.dp),
                        color = colors.textPrimary
                    )
                }
            }
        }
    }
}
