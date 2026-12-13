package com.example.data.remote

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.local.SessionStorage
import com.example.data.model.IgSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

data class BridgeHttpResponse(
    val statusCode: Int,
    val body: String,
    val error: String? = null,
)

data class DomActionResult(
    val success: Boolean,
    val isAlreadyInDesiredState: Boolean = false,
    val isPrivateRequested: Boolean = false,
    val isRateLimited: Boolean = false,
    val isChallenge: Boolean = false,
    val isNotFound: Boolean = false,
    val message: String = "",
)

class WebViewApiBridge(private val appContext: Context) {

    companion object {
        const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        private const val ORIGIN_URL = "https://www.instagram.com/"
    }

    private val initMutex = Mutex()
    private val actionMutex = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<BridgeHttpResponse>>()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var pageLoaded = false

    @Volatile
    private var readyDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var latestWwwClaim: String = "0"

    private inner class JsBridge {
        @JavascriptInterface
        fun onFetchResult(requestId: String, jsonPayload: String) {
            val deferred = pending.remove(requestId) ?: return
            val parsed = runCatching {
                val obj = JSONObject(jsonPayload)
                val claim = obj.optString("claim", "")
                if (claim.isNotBlank() && claim != "null") {
                    latestWwwClaim = claim
                }
                BridgeHttpResponse(
                    statusCode = obj.optInt("status", 0),
                    body = obj.optString("body", ""),
                    error = obj.optString("error", "").takeIf { it.isNotBlank() },
                )
            }.getOrElse {
                BridgeHttpResponse(statusCode = 0, body = "", error = it.localizedMessage)
            }
            deferred.complete(parsed)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreateAttachedWebView(context: Context): WebView {
        val wv = ensureWebViewInstance(context)
        (wv.parent as? ViewGroup)?.removeView(wv)
        return wv
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewInstance(context: Context): WebView {
        webView?.let { return it }
        CookieManager.getInstance().setAcceptCookie(true)
        val wv = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(1, 1)
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            visibility = View.VISIBLE
            setLayerType(View.LAYER_TYPE_NONE, null)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = CHROME_UA
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(JsBridge(), "AndroidIgBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val u = request?.url?.toString().orEmpty()
                    return !u.startsWith("http://") && !u.startsWith("https://") ||
                        u.contains("applink.instagram.com", ignoreCase = true)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank() && url.contains("instagram.com")) {
                        pageLoaded = true
                        readyDeferred?.complete(Unit)
                    }
                }
            }
        }
        webView = wv
        return wv
    }

    private fun snapshotInstagramCookies(): Map<String, String> = runCatching {
        val raw = CookieManager.getInstance().getCookie(ORIGIN_URL).orEmpty()
        SessionStorage.parseCookieString(raw)
    }.getOrDefault(emptyMap())

    private fun normalizeCookieSessionId(raw: String): String {
        val trimmed = raw.trim().trim('"')
        if (trimmed.isBlank()) return ""
        return runCatching { URLDecoder.decode(trimmed, "UTF-8") }.getOrDefault(trimmed)
    }

    private suspend fun replaceCookiesInManager(cookies: Map<String, String>) {
        try {
            val manager = CookieManager.getInstance()
            withTimeout(2_500) {
                suspendCancellableCoroutine { cont ->
                    manager.removeAllCookies {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
            manager.setAcceptCookie(true)
            cookies.forEach { (k, v) ->
                val cleanKey = k.trim()
                val cleanVal = v.replace(";", "").replace("\r", "").replace("\n", "").trim()
                if (cleanKey.isNotBlank() && cleanVal.isNotBlank()) {
                    manager.setCookie(ORIGIN_URL, "$cleanKey=$cleanVal; Path=/; Domain=.instagram.com")
                }
            }
            manager.flush()
            delay(150)
        } catch (c: CancellationException) {
            if (c !is TimeoutCancellationException) throw c
        } catch (_: Throwable) {
        }
    }

    private fun sessionCookieMap(session: IgSession): Map<String, String> {
        val parsed = SessionStorage.parseCookieString(session.cookiesRaw).toMutableMap()
        if (session.sessionId.isNotBlank()) parsed["sessionid"] = session.sessionId
        if (session.userId.isNotBlank()) parsed["ds_user_id"] = session.userId
        if (session.csrfToken.isNotBlank()) parsed["csrftoken"] = session.csrfToken
        return parsed
    }

    private fun ensureSessionCookiesInManager(session: IgSession?) {
        if (session == null) return
        runCatching {
            val manager = CookieManager.getInstance()
            manager.setAcceptCookie(true)
            val existing = manager.getCookie(ORIGIN_URL).orEmpty()
            val existingMap = SessionStorage.parseCookieString(existing)
            if (session.sessionId.isNotBlank() &&
                normalizeCookieSessionId(existingMap["sessionid"].orEmpty()) != normalizeCookieSessionId(session.sessionId)
            ) {
                sessionCookieMap(session).forEach { (k, v) ->
                    manager.setCookie(ORIGIN_URL, "$k=$v; Path=/; Domain=.instagram.com")
                }
                manager.flush()
            }
        }
    }

    private fun readLiveCsrfToken(fallback: String): String {
        val live = runCatching {
            val raw = CookieManager.getInstance().getCookie(ORIGIN_URL).orEmpty()
            SessionStorage.parseCookieString(raw)["csrftoken"]
        }.getOrNull()
        return live?.takeIf { it.isNotBlank() } ?: fallback
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureInitialized(session: IgSession?) {
        ensureSessionCookiesInManager(session)
        if (webView != null && pageLoaded) return

        initMutex.withLock {
            if (webView != null && pageLoaded) return@withLock

            val deferred = CompletableDeferred<Unit>()
            readyDeferred = deferred

            withContext(Dispatchers.Main) {
                val wv = ensureWebViewInstance(appContext)
                val currentUrl = wv.url.orEmpty()
                if (!currentUrl.contains("instagram.com")) {
                    wv.loadUrl(ORIGIN_URL)
                } else {
                    pageLoaded = true
                    deferred.complete(Unit)
                }
            }

            try {
                withTimeout(15_000) {
                    deferred.await()
                }
            } catch (_: TimeoutCancellationException) {
            }
            pageLoaded = true
        }
    }

    /**
     * Temporarily loads [session] cookies + [targetUrl] into the hidden Chromium WebView,
     * runs [block], and restores the original user's cookies afterward so the active session
     * is never lost when executing multi-account pool actions.
     */
    private suspend fun <T> withTemporarySessionPage(
        session: IgSession,
        targetUrl: String,
        forceReloadSameSession: Boolean = false,
        block: suspend (WebView) -> T,
    ): T {
        val previousCookies = snapshotInstagramCookies()
        val prevSessionId = previousCookies["sessionid"].orEmpty()
        val switchingUser = session.sessionId.isNotBlank() &&
            normalizeCookieSessionId(prevSessionId) != normalizeCookieSessionId(session.sessionId)

        val wv = withContext(Dispatchers.Main) {
            ensureWebViewInstance(appContext)
        }

        if (switchingUser) {
            latestWwwClaim = "0"
            pageLoaded = false
            withContext(Dispatchers.Main) {
                wv.evaluateJavascript(
                    "try{sessionStorage.clear();localStorage.removeItem('www-claim-v2');}catch(_){}",
                    null,
                )
            }
            replaceCookiesInManager(sessionCookieMap(session))
        }

        return try {
            val currentUrl = withContext(Dispatchers.Main) { wv.url.orEmpty() }
            val needsNavigation = switchingUser ||
                forceReloadSameSession ||
                !pageLoaded ||
                !currentUrl.startsWith(targetUrl.substringBefore("?"), ignoreCase = true)

            if (needsNavigation) {
                val loadDeferred = CompletableDeferred<Unit>()
                readyDeferred = loadDeferred
                withContext(Dispatchers.Main) {
                    wv.loadUrl(targetUrl)
                }
                try {
                    withTimeout(14_000) {
                        loadDeferred.await()
                    }
                } catch (_: TimeoutCancellationException) {
                }
                pageLoaded = true
                delay(650)
            }

            block(wv)
        } finally {
            if (switchingUser) {
                latestWwwClaim = "0"
                pageLoaded = false
                withContext(Dispatchers.Main) {
                    wv.evaluateJavascript(
                        "try{sessionStorage.clear();localStorage.removeItem('www-claim-v2');}catch(_){}",
                        null,
                    )
                }
                if (prevSessionId.isNotBlank()) {
                    replaceCookiesInManager(previousCookies)
                }
            }
        }
    }

    suspend fun reset() {
        initMutex.withLock {
            pageLoaded = false
            latestWwwClaim = "0"
            withContext(Dispatchers.Main) {
                webView?.loadUrl("about:blank")
            }
        }
    }

    suspend fun clearAllCookies() {
        initMutex.withLock {
            pageLoaded = false
            latestWwwClaim = "0"
            withContext(Dispatchers.Main) {
                runCatching { WebStorage.getInstance().deleteAllData() }
                webView?.let { wv ->
                    wv.stopLoading()
                    wv.clearHistory()
                    wv.clearFormData()
                    wv.evaluateJavascript("try{localStorage.clear();sessionStorage.clear();}catch(_){}", null)
                    wv.loadUrl("about:blank")
                }
            }
        }
        try {
            val manager = CookieManager.getInstance()
            withTimeout(3_000) {
                suspendCancellableCoroutine { cont ->
                    manager.removeSessionCookies {
                        manager.removeAllCookies {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
            manager.flush()
            delay(120)
        } catch (c: CancellationException) {
            if (c !is TimeoutCancellationException) throw c
        } catch (_: Throwable) {
        }
    }

    suspend fun request(
        url: String,
        method: String = "GET",
        formParams: Map<String, String> = emptyMap(),
        csrfFallback: String = "",
        session: IgSession? = null,
        isXhr: Boolean = true,
    ): BridgeHttpResponse = actionMutex.withLock {
        ensureInitialized(session)
        val wv = webView ?: return@withLock BridgeHttpResponse(0, "", "WebView tayyor emas")
        executeFetchInsideWebView(wv, url, method, formParams, csrfFallback, isXhr)
    }

    suspend fun requestWithSessionContext(
        url: String,
        method: String = "POST",
        formParams: Map<String, String> = emptyMap(),
        session: IgSession,
        pageContextUrl: String = ORIGIN_URL,
    ): BridgeHttpResponse = actionMutex.withLock {
        withTemporarySessionPage(session, pageContextUrl) { wv ->
            executeFetchInsideWebView(
                wv = wv,
                url = url,
                method = method,
                formParams = formParams,
                csrfFallback = session.csrfToken,
                isXhr = true,
            )
        }
    }

    suspend fun performCommentAction(
        mediaId: String,
        shortCode: String,
        commentText: String,
        session: IgSession,
    ): BridgeHttpResponse = actionMutex.withLock {
        val pageUrl = if (shortCode.isNotBlank()) "${ORIGIN_URL}p/$shortCode/" else ORIGIN_URL
        withTemporarySessionPage(
            session = session,
            targetUrl = pageUrl,
            forceReloadSameSession = false,
        ) { wv ->
            // Wait slightly for React / Polaris state & media metadata hydration
            var resolvedMediaId = mediaId
            for (attempt in 0 until 8) {
                val extractedId = evaluateString(wv, EXTRACT_PAGE_MEDIA_ID_JS)
                if (extractedId == "LOGIN" || extractedId == "CHALLENGE") {
                    return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 403,
                        body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                    )
                }
                if (extractedId.isNotBlank() && extractedId.all { it.isDigit() }) {
                    resolvedMediaId = extractedId
                    break
                }
                delay(350)
            }

            // 1. Try real Chromium XHR inside the post page context (/api/v1/web/comments/{id}/add/)
            val webAddResp = executeFetchInsideWebView(
                wv = wv,
                url = "${ORIGIN_URL}api/v1/web/comments/$resolvedMediaId/add/",
                method = "POST",
                formParams = mapOf("comment_text" to commentText),
                csrfFallback = session.csrfToken,
                isXhr = true,
            )
            val webAddJson = runCatching { JSONObject(webAddResp.body.trimStart().removePrefix("for (;;);").trimStart()) }.getOrNull()
            if (webAddResp.statusCode in 200..299 && webAddJson != null && !webAddJson.optString("status").equals("fail", true)) {
                return@withTemporarySessionPage webAddResp
            }
            if (webAddResp.statusCode == 429 || webAddJson?.optBoolean("require_login", false) == true) {
                return@withTemporarySessionPage webAddResp
            }

            // 2. Try Instagram v1 media comment XHR inside Chromium WebView (/api/v1/media/{id}/comment/)
            val v1CommentResp = executeFetchInsideWebView(
                wv = wv,
                url = "${ORIGIN_URL}api/v1/media/$resolvedMediaId/comment/",
                method = "POST",
                formParams = mapOf(
                    "comment_text" to commentText,
                    "idempotence_token" to UUID.randomUUID().toString(),
                    "container_module" to "comments_v2_feed_timeline",
                ),
                csrfFallback = session.csrfToken,
                isXhr = true,
            )
            val v1Json = runCatching { JSONObject(v1CommentResp.body.trimStart().removePrefix("for (;;);").trimStart()) }.getOrNull()
            if (v1CommentResp.statusCode in 200..299 && v1Json != null && !v1Json.optString("status").equals("fail", true)) {
                return@withTemporarySessionPage v1CommentResp
            }
            if (v1CommentResp.statusCode == 429 || v1Json?.optBoolean("require_login", false) == true) {
                return@withTemporarySessionPage v1CommentResp
            }

            val bestXhrResp = if (v1CommentResp.statusCode != 404 && v1CommentResp.statusCode != 0) {
                v1CommentResp
            } else {
                webAddResp
            }

            // 3. Fallback to real WebView DOM comment submission on the post page
            if (shortCode.isBlank()) {
                return@withTemporarySessionPage bestXhrResp
            }

            var hasBox = evaluateString(wv, CHECK_COMMENT_INPUT_JS)
            if (hasBox == "NONE") {
                evaluateString(wv, CLICK_OPEN_COMMENT_ICON_JS)
                for (i in 0 until 8) {
                    delay(350)
                    hasBox = evaluateString(wv, CHECK_COMMENT_INPUT_JS)
                    if (hasBox == "READY" || hasBox == "LOGIN" || hasBox == "CHALLENGE") break
                }
            }
            if (hasBox == "LOGIN" || hasBox == "CHALLENGE") {
                return@withTemporarySessionPage BridgeHttpResponse(
                    statusCode = 403,
                    body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                )
            }
            if (hasBox != "READY") {
                return@withTemporarySessionPage bestXhrResp
            }

            val setResult = evaluateString(wv, buildSetAndSubmitCommentJs(commentText))
            if (setResult != "SUBMITTED") {
                return@withTemporarySessionPage bestXhrResp
            }

            for (i in 0 until 14) {
                delay(350)
                val poll = evaluateString(wv, POLL_COMMENT_SUBMITTED_JS)
                when (poll) {
                    "POSTED" -> return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 200,
                        body = "{\"status\":\"ok\",\"via\":\"dom\"}",
                    )
                    "RATE_LIMIT" -> return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 429,
                        body = "{\"status\":\"fail\",\"message\":\"Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.\"}",
                    )
                    "LOGIN", "CHALLENGE" -> return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 403,
                        body = "{\"require_login\":true,\"message\":\"Instagram tasdiqlash so'ramoqda.\"}",
                    )
                }
            }
            bestXhrResp
        }
    }

    suspend fun performMediaLikeAction(
        mediaId: String,
        shortCode: String,
        like: Boolean,
        session: IgSession,
    ): BridgeHttpResponse = actionMutex.withLock {
        val pageUrl = if (shortCode.isNotBlank()) "${ORIGIN_URL}p/$shortCode/" else ORIGIN_URL
        withTemporarySessionPage(
            session = session,
            targetUrl = pageUrl,
            forceReloadSameSession = shortCode.isNotBlank(),
        ) { wv ->
            var resolvedMediaId = mediaId
            for (attempt in 0 until 6) {
                val extractedId = evaluateString(wv, EXTRACT_PAGE_MEDIA_ID_JS)
                if (extractedId == "LOGIN" || extractedId == "CHALLENGE") {
                    return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 403,
                        body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                    )
                }
                if (extractedId.isNotBlank() && extractedId.all { it.isDigit() }) {
                    resolvedMediaId = extractedId
                    break
                }
                delay(300)
            }

            val endpoint = if (like) "like" else "unlike"
            val xhrResp = executeFetchInsideWebView(
                wv = wv,
                url = "${ORIGIN_URL}api/v1/web/likes/$resolvedMediaId/$endpoint/",
                method = "POST",
                formParams = emptyMap(),
                csrfFallback = session.csrfToken,
                isXhr = true,
            )
            val xhrJson = runCatching { JSONObject(xhrResp.body.trimStart().removePrefix("for (;;);").trimStart()) }.getOrNull()
            if (xhrResp.statusCode in 200..299 && xhrJson != null && !xhrJson.optString("status").equals("fail", true)) {
                return@withTemporarySessionPage xhrResp
            }

            if (shortCode.isNotBlank()) {
                val domClick = evaluateString(wv, buildClickLikeButtonJs(like))
                if (domClick == "CLICKED" || domClick == "ALREADY") {
                    delay(450)
                    return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 200,
                        body = "{\"status\":\"ok\",\"via\":\"dom\"}",
                    )
                }
            }
            xhrResp
        }
    }

    private suspend fun executeFetchInsideWebView(
        wv: WebView,
        url: String,
        method: String,
        formParams: Map<String, String>,
        csrfFallback: String,
        isXhr: Boolean,
    ): BridgeHttpResponse {
        val liveCsrf = readLiveCsrfToken(csrfFallback)
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<BridgeHttpResponse>()
        pending[requestId] = deferred

        val encodedBody = if (method.equals("POST", ignoreCase = true) && formParams.isNotEmpty()) {
            formParams.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
        } else {
            ""
        }

        val headersJson = if (isXhr) {
            """
            {
              'accept': '*/*',
              'x-ig-app-id': '936619743392459',
              'x-asbd-id': '129477',
              'x-requested-with': 'XMLHttpRequest',
              'x-ig-www-claim': claimVal,
              'x-csrftoken': csrf
            }
            """.trimIndent()
        } else {
            """
            {
              'accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8'
            }
            """.trimIndent()
        }

        val js = """
            (async function() {
              try {
                var m = document.cookie.match(/(?:^|;\s*)csrftoken=([^;]+)/);
                var docCsrf = m ? decodeURIComponent(m[1]) : '';
                var csrf = docCsrf || ${JSONObject.quote(liveCsrf)};
                if (!csrf && document.documentElement) {
                  var hm = document.documentElement.innerHTML.match(/"csrf_token"\s*:\s*"([^"]+)"/);
                  if (hm) csrf = hm[1];
                }
                var claimVal = ${JSONObject.quote(latestWwwClaim)};
                if (!claimVal || claimVal === '0') {
                  try {
                    claimVal = sessionStorage.getItem('www-claim-v2') || localStorage.getItem('www-claim-v2') || '0';
                  } catch(_) { claimVal = '0'; }
                }
                var opts = {
                  method: ${JSONObject.quote(method.uppercase())},
                  credentials: 'include',
                  headers: $headersJson
                };
                if (${if (isXhr) "true" else "false"} && document.documentElement) {
                  var rh = document.documentElement.innerHTML.match(/"rollout_hash"\s*:\s*"([^"]+)"/);
                  if (rh && rh[1]) opts.headers['x-instagram-ajax'] = rh[1];
                }
                if (${JSONObject.quote(method.uppercase())} === 'POST') {
                  opts.headers['content-type'] = 'application/x-www-form-urlencoded';
                  opts.body = ${JSONObject.quote(encodedBody)};
                }
                var res = await fetch(${JSONObject.quote(url)}, opts);
                var newClaim = res.headers ? (res.headers.get('x-ig-set-www-claim') || '') : '';
                var txt = await res.text();
                AndroidIgBridge.onFetchResult(${JSONObject.quote(requestId)}, JSON.stringify({
                  status: res.status,
                  claim: newClaim,
                  body: txt
                }));
              } catch (e) {
                AndroidIgBridge.onFetchResult(${JSONObject.quote(requestId)}, JSON.stringify({
                  status: 0,
                  claim: '',
                  body: '',
                  error: String(e)
                }));
              }
            })();
        """.trimIndent()

        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(js, null)
        }

        return try {
            withTimeout(25_000) {
                deferred.await()
            }
        } catch (_: TimeoutCancellationException) {
            pending.remove(requestId)
            BridgeHttpResponse(0, "", "So'rov vaqti tugadi")
        } catch (c: CancellationException) {
            pending.remove(requestId)
            throw c
        } catch (e: Exception) {
            pending.remove(requestId)
            BridgeHttpResponse(0, "", e.localizedMessage ?: "So'rov bajarilmadi")
        }
    }

    suspend fun performProfileAction(
        username: String,
        follow: Boolean,
        session: IgSession,
    ): DomActionResult = actionMutex.withLock {
        val clean = username.trim().removePrefix("@")
        if (clean.isBlank()) {
            return@withLock DomActionResult(success = false, message = "Username bo'sh")
        }

        val profileUrl = "https://www.instagram.com/$clean/"
        withTemporarySessionPage(
            session = session,
            targetUrl = profileUrl,
            forceReloadSameSession = true,
        ) { wv ->
            val checkScript = buildCheckProfileStateJs(clean)
            var currentState = "LOADING"
            for (attempt in 0 until 20) {
                currentState = evaluateString(wv, checkScript)
                if (currentState != "LOADING") break
                delay(350)
            }

            when (currentState) {
                "LOGIN", "CHALLENGE" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        isChallenge = true,
                        message = "Instagram sessiyani tasdiqlashni so'ramoqda. Brauzerda tasdiqlang.",
                    )
                }
                "NOT_FOUND" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        isNotFound = true,
                        message = "@$clean profili topilmadi",
                    )
                }
                "LOADING" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "@$clean sahifasi yuklanmadi",
                    )
                }
            }

            if (follow) {
                if (currentState == "FOLLOWING" || currentState == "REQUESTED") {
                    return@withTemporarySessionPage DomActionResult(
                        success = true,
                        isAlreadyInDesiredState = true,
                        isPrivateRequested = currentState == "REQUESTED",
                    )
                }
                if (currentState != "FOLLOW") {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "Obuna tugmasi topilmadi ($currentState)",
                    )
                }

                val clicked = evaluateString(wv, CLICK_FOLLOW_JS)
                if (clicked != "CLICKED") {
                    return@withTemporarySessionPage DomActionResult(success = false, message = "Obuna tugmasini bosib bo'lmadi")
                }

                for (attempt in 0 until 14) {
                    delay(350)
                    val next = evaluateString(wv, checkScript)
                    if (next == "FOLLOWING" || next == "REQUESTED") {
                        return@withTemporarySessionPage DomActionResult(
                            success = true,
                            isPrivateRequested = next == "REQUESTED",
                        )
                    }
                    if (next == "RATE_LIMIT") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isRateLimited = true,
                            message = "Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.",
                        )
                    }
                    if (next == "CHALLENGE" || next == "LOGIN") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isChallenge = true,
                            message = "Instagram tasdiqlash so'ramoqda.",
                        )
                    }
                }
                return@withTemporarySessionPage DomActionResult(
                    success = false,
                    message = "Obuna bo'lish holati tasdiqlanmadi",
                )
            } else {
                if (currentState == "FOLLOW") {
                    return@withTemporarySessionPage DomActionResult(
                        success = true,
                        isAlreadyInDesiredState = true,
                    )
                }
                if (currentState != "FOLLOWING" && currentState != "REQUESTED") {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "Obunani uzish tugmasi topilmadi ($currentState)",
                    )
                }

                val openedMenu = evaluateString(wv, CLICK_FOLLOWING_JS)
                if (openedMenu != "CLICKED") {
                    return@withTemporarySessionPage DomActionResult(success = false, message = "Obuna tugmasini bosib bo'lmadi")
                }

                var confirmed = false
                for (attempt in 0 until 14) {
                    delay(280)
                    val stateNow = evaluateString(wv, checkScript)
                    if (stateNow == "FOLLOW") {
                        return@withTemporarySessionPage DomActionResult(success = true)
                    }
                    val clickConfirm = evaluateString(wv, CLICK_UNFOLLOW_CONFIRM_JS)
                    if (clickConfirm == "CLICKED") {
                        confirmed = true
                        break
                    }
                }

                if (!confirmed) {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "Obunani uzishni tasdiqlash oynasi topilmadi",
                    )
                }

                for (attempt in 0 until 14) {
                    delay(350)
                    val next = evaluateString(wv, checkScript)
                    if (next == "FOLLOW") {
                        return@withTemporarySessionPage DomActionResult(success = true)
                    }
                    if (next == "RATE_LIMIT") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isRateLimited = true,
                            message = "Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.",
                        )
                    }
                    if (next == "CHALLENGE" || next == "LOGIN") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isChallenge = true,
                            message = "Instagram tasdiqlash so'ramoqda.",
                        )
                    }
                }
                return@withTemporarySessionPage DomActionResult(
                    success = false,
                    message = "Obunani uzish holati tasdiqlanmadi",
                )
            }
        }
    }

    private suspend fun evaluateString(wv: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(script) { raw ->
                val cleaned = raw?.trim()?.removeSurrounding("\"")?.replace("\\\"", "\"") ?: ""
                deferred.complete(cleaned)
            }
        }
        return try {
            withTimeout(5_000) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            ""
        }
    }

    private val EXTRACT_PAGE_MEDIA_ID_JS = """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            var html = document.documentElement ? document.documentElement.innerHTML : '';
            var m = html.match(/"media_id"\s*:\s*"(\d+)"/)
                 || html.match(/instagram:\/\/media\?id=(\d+)/)
                 || html.match(/"props"\s*:\s*\{[^}]*"media_id"\s*:\s*"(\d+)"/);
            return m ? m[1] : '';
          } catch (e) { return ''; }
        })();
    """.trimIndent()

    private val CHECK_COMMENT_INPUT_JS = """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            var ta = document.querySelector('form textarea, textarea[aria-label], textarea[placeholder], textarea, form [contenteditable="true"], [role="textbox"][contenteditable="true"], div[contenteditable="true"]');
            return ta ? 'READY' : 'NONE';
          } catch(e) { return 'NONE'; }
        })();
    """.trimIndent()

    private val CLICK_OPEN_COMMENT_ICON_JS = """
        (function() {
          try {
            var keys = ['comment', 'comments', 'izoh', 'коммент', 'yorum'];
            var svgs = document.querySelectorAll('svg[aria-label], button[aria-label], [role="button"][aria-label]');
            for (var i = 0; i < svgs.length; i++) {
              var lbl = (svgs[i].getAttribute('aria-label') || '').toLowerCase();
              for (var k = 0; k < keys.length; k++) {
                if (lbl.indexOf(keys[k]) >= 0) {
                  var target = svgs[i].closest('button, [role="button"]') || svgs[i];
                  target.click();
                  return 'CLICKED';
                }
              }
            }
          } catch(e) {}
          return 'NONE';
        })();
    """.trimIndent()

    private fun buildSetAndSubmitCommentJs(commentText: String): String {
        val quotedText = JSONObject.quote(commentText)
        return """
            (function() {
              try {
                var ta = document.querySelector('form textarea, textarea[aria-label], textarea[placeholder], textarea, form [contenteditable="true"], [role="textbox"][contenteditable="true"], div[contenteditable="true"]');
                if (!ta) return 'NO_INPUT';
                ta.focus();
                if (ta.tagName === 'TEXTAREA') {
                  var lastVal = ta.value;
                  var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                  setter.call(ta, $quotedText);
                  if (ta._valueTracker) {
                    ta._valueTracker.setValue(lastVal);
                  }
                  ta.dispatchEvent(new Event('input', { bubbles: true }));
                  ta.dispatchEvent(new Event('change', { bubbles: true }));
                } else {
                  try {
                    document.execCommand('selectAll', false, null);
                    document.execCommand('insertText', false, $quotedText);
                  } catch(_) {
                    ta.textContent = $quotedText;
                  }
                  ta.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: $quotedText }));
                }
                setTimeout(function() {
                  try {
                    var form = ta.closest('form') || document;
                    var postLabels = ['post', 'chop etish', 'yuborish', 'joylash', 'опубликовать', 'отправить', 'paylaş', 'publicar', 'publier', 'send'];
                    var btns = form.querySelectorAll('button, [role="button"], div[role="button"]');
                    for (var i = 0; i < btns.length; i++) {
                      var t = (btns[i].innerText || btns[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                      var type = (btns[i].getAttribute('type') || '').toLowerCase();
                      if (type === 'submit' || postLabels.indexOf(t) >= 0) {
                        if (!btns[i].disabled && btns[i].getAttribute('aria-disabled') !== 'true') {
                          btns[i].click();
                          return;
                        }
                      }
                    }
                    if (ta.closest('form') && ta.closest('form').requestSubmit) {
                      ta.closest('form').requestSubmit();
                    } else {
                      ta.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                      ta.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    }
                  } catch(_) {}
                }, 420);
                return 'SUBMITTED';
              } catch(e) {
                return 'ERR';
              }
            })();
        """.trimIndent()
    }

    private val POLL_COMMENT_SUBMITTED_JS = """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
            if (bodyTxt.indexOf('try again later') >= 0 || bodyTxt.indexOf("couldn't post") >= 0) return 'RATE_LIMIT';
            var ta = document.querySelector('form textarea, textarea[aria-label], textarea[placeholder], textarea, form [contenteditable="true"], [role="textbox"][contenteditable="true"], div[contenteditable="true"]');
            if (!ta) return 'POSTED';
            var cur = (ta.tagName === 'TEXTAREA' ? (ta.value || '') : (ta.innerText || ta.textContent || '')).trim();
            if (cur === '') return 'POSTED';
            return 'WAIT';
          } catch(e) { return 'WAIT'; }
        })();
    """.trimIndent()

    private fun buildClickLikeButtonJs(like: Boolean): String {
        val targetKeys = if (like) {
            "['like','yoqdi','нравится','beğen','me gusta']"
        } else {
            "['unlike','yoqmadi','не нравится','beğenmekten vazgeç']"
        }
        val alreadyKeys = if (like) {
            "['unlike','не нравится']"
        } else {
            "['like','нравится']"
        }
        return """
            (function() {
              try {
                var targets = $targetKeys;
                var already = $alreadyKeys;
                var els = document.querySelectorAll('main svg[aria-label], article svg[aria-label], section svg[aria-label], svg[aria-label]');
                for (var i = 0; i < els.length; i++) {
                  var lbl = (els[i].getAttribute('aria-label') || '').trim().toLowerCase();
                  if (already.indexOf(lbl) >= 0) return 'ALREADY';
                  if (targets.indexOf(lbl) >= 0) {
                    var btn = els[i].closest('button, [role="button"]') || els[i];
                    btn.click();
                    return 'CLICKED';
                  }
                }
              } catch(e) {}
              return 'NONE';
            })();
        """.trimIndent()
    }

    private fun buildCheckProfileStateJs(expectedUsername: String): String {
        val quotedUser = JSONObject.quote(expectedUsername.lowercase())
        return """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            if (href.indexOf($quotedUser) < 0) return 'LOADING';
            var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
            if (bodyTxt.indexOf('try again later') >= 0 || bodyTxt.indexOf('we restrict certain activity') >= 0) return 'RATE_LIMIT';
            if (bodyTxt.indexOf("page isn't available") >= 0 || bodyTxt.indexOf('may be broken') >= 0) return 'NOT_FOUND';

            var followLabels = ['follow','follow back','подписаться','подписаться в ответ',"obuna bo'lish","obuna bo‘lish","obuna bo'ling","obuna bo‘ling",'kuzatish','takip et','seguir','suivre','folgen'];
            var followingLabels = ['following','вы подписаны','подписки','obunadasiz',"obuna bo'lgansiz","obuna bo‘lgansiz",'kuzatilmoqda','kuzatuvdasiz','takiptesin','siguiendo','abonné(e)'];
            var requestedLabels = ['requested','запрос отправлен',"so'rov yuborildi","so‘rov yuborildi",'istek gönderildi'];

            var els = document.querySelectorAll('header button, header [role="button"], main button, main [role="button"]');
            for (var i = 0; i < els.length; i++) {
              if (!els[i].getClientRects || els[i].getClientRects().length === 0) continue;
              var t = (els[i].innerText || els[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
              if (followingLabels.indexOf(t) >= 0) return 'FOLLOWING';
              if (requestedLabels.indexOf(t) >= 0) return 'REQUESTED';
              if (followLabels.indexOf(t) >= 0) return 'FOLLOW';
            }
            return 'LOADING';
          } catch (e) {
            return 'LOADING';
          }
        })();
        """.trimIndent()
    }

    private val CLICK_FOLLOW_JS = """
        (function() {
          var followLabels = ['follow','follow back','подписаться','подписаться в ответ',"obuna bo'lish","obuna bo‘lish","obuna bo'ling","obuna bo‘ling",'kuzatish','takip et','seguir','suivre','folgen'];
          var els = document.querySelectorAll('header button, header [role="button"], main button, main [role="button"]');
          for (var i = 0; i < els.length; i++) {
            if (!els[i].getClientRects || els[i].getClientRects().length === 0) continue;
            if (els[i].disabled || els[i].getAttribute('aria-disabled') === 'true') continue;
            var t = (els[i].innerText || els[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (followLabels.indexOf(t) >= 0) {
              try { els[i].scrollIntoView({ block: 'center' }); } catch(_) {}
              els[i].click();
              return 'CLICKED';
            }
          }
          return 'NONE';
        })();
    """.trimIndent()

    private val CLICK_FOLLOWING_JS = """
        (function() {
          var labels = ['following','requested','вы подписаны','подписки','запрос отправлен','obunadasiz',"obuna bo'lgansiz","obuna bo‘lgansiz",'kuzatilmoqda','kuzatuvdasiz',"so'rov yuborildi","so‘rov yuborildi",'takiptesin','istek gönderildi','siguiendo','abonné(e)'];
          var els = document.querySelectorAll('header button, header [role="button"], main button, main [role="button"]');
          for (var i = 0; i < els.length; i++) {
            if (!els[i].getClientRects || els[i].getClientRects().length === 0) continue;
            var t = (els[i].innerText || els[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (labels.indexOf(t) >= 0) {
              try { els[i].scrollIntoView({ block: 'center' }); } catch(_) {}
              els[i].click();
              return 'CLICKED';
            }
          }
          return 'NONE';
        })();
    """.trimIndent()

    private val CLICK_UNFOLLOW_CONFIRM_JS = """
        (function() {
          var labels = ['unfollow','отменить подписку','отписаться','obunani bekor qilish','obunadan chiqish','takibi bırak','takipten çık','dejar de seguir','ne plus suivre'];
          var els = document.querySelectorAll('[role="dialog"] button, [role="dialog"] [role="button"], button, [role="button"]');
          for (var i = 0; i < els.length; i++) {
            var t = (els[i].innerText || els[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (labels.indexOf(t) >= 0) {
              els[i].click();
              return 'CLICKED';
            }
          }
          return 'NONE';
        })();
    """.trimIndent()
}
