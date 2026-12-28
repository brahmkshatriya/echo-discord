package dev.brahmkshatriya.echo.extension.discord

import dev.brahmkshatriya.echo.dsl.EchoCredentials
import dev.brahmkshatriya.echo.dsl.EchoEventEmitter
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.AuthResult
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import dev.brahmkshatriya.echo.models.ExtensionEvent
import dev.brahmkshatriya.echo.models.WebViewResult
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.toImageSource
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.ceil
import kotlin.time.Clock
import kotlinx.serialization.json.Json

internal class DiscordAuthManager(
    private val http: HttpClient,
    private val credentials: EchoCredentials,
    private val events: EchoEventEmitter,
    private val log: EchoLogger,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val json = Json { ignoreUnknownKeys = true }

    private enum class TokenAttemptStatus {
        Refreshed,
        Rejected,
        TransientFailure,
    }

    var currentAccount: Account? = null
        private set

    var authToken: String? = null
        private set

    var accessToken: String? = null
        private set

    var refreshToken: String? = null
        private set

    var expiresAtMs: Long? = null
        private set

    private var oauthRateLimitUntilMs: Long = 0L

    val isSignedIn: Boolean
        get() = currentAccount != null && (!accessToken.isNullOrBlank() || !authToken.isNullOrBlank())

    suspend fun completeWebLogin(
        result: WebViewResult,
        onBeforeAccountReplace: (suspend () -> Unit)? = null,
    ): AuthResult {
        val rawAuthToken = extractAuthToken(result)
            ?: throw EchoError.LoginRequired.asException("Could not read Discord login token. Please try signing in again.")

        val tokenResp = authorizeAndExchange(rawAuthToken)
        val newAccess = tokenResp.accessToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw EchoError.LoginRequired.asException("Discord OAuth2 response did not include an access token.")

        val user = fetchCurrentUser(newAccess)
        val account = Account(
            id = user.id,
            name = user.displayName(),
            subtitle = "@${user.username}",
            avatar = user.avatarUrl()?.toImageSource(),
        )
        val previous = currentAccount
        if (previous != null && previous.id != account.id) {
            onBeforeAccountReplace?.invoke()
        }
        val newExpiresAt = tokenResp.expiresIn?.takeIf { it > 0L }?.let { nowMs() + it * 1_000L }
        saveTokens(
            account = account,
            userAuthToken = rawAuthToken,
            access = newAccess,
            refresh = tokenResp.refreshToken?.trim()?.takeIf { it.isNotEmpty() },
            expiresAt = newExpiresAt,
        )
        oauthRateLimitUntilMs = 0L
        return AuthResult(account)
    }

    suspend fun onAccountChanged(account: Account?) {
        currentAccount = account
        clearInMemoryTokens()
        oauthRateLimitUntilMs = 0L

        if (account == null) {
            safeRemoveCredential(AUTH_CREDENTIAL_NAME)
            return
        }

        val storedAuth =
            safeGetCredential(authTokenKey(account.id))?.trim()?.takeIf { it.isNotEmpty() }
        val storedAccess =
            safeGetCredential(accessTokenKey(account.id))?.trim()?.takeIf { it.isNotEmpty() }
        val storedRefresh =
            safeGetCredential(refreshTokenKey(account.id))?.trim()?.takeIf { it.isNotEmpty() }
        val storedExpires = safeGetCredential(expiresAtKey(account.id))?.toLongOrNull()

        if (currentAccount?.id != account.id) return

        authToken = storedAuth
        accessToken = storedAccess
        refreshToken = storedRefresh
        expiresAtMs = storedExpires

        if (storedAccess != null) {
            bindBearerHeader(storedAccess)
        } else {
            safeRemoveCredential(AUTH_CREDENTIAL_NAME)
        }
    }

    suspend fun ensureFreshAccessToken(): String? {
        val current = accessToken
        val now = nowMs()
        if (current == null) {
            if (!authToken.isNullOrBlank()) {
                refreshAccessToken(failedToken = null)
            }
            return accessToken
        }
        val exp = expiresAtMs
        val isExpired = exp != null && now >= exp
        val needsRefresh = exp != null &&
                (!refreshToken.isNullOrBlank() || !authToken.isNullOrBlank()) &&
                now + PROACTIVE_REFRESH_BUFFER_MS >= exp
        if (needsRefresh) {
            val refreshed = refreshAccessToken(failedToken = current)
            if (!refreshed && isExpired) {
                return null
            }
        }
        return accessToken
    }

    /**
     * Rotates the Discord OAuth2 access token using `refresh_token` first, then falls back to
     * automatic PreMiD PKCE re-authorization via the saved Discord user token.
     * Runs lock-free to avoid deadlocks if a Wasmtime call is cancelled mid-I/O.
     */
    suspend fun refreshAccessToken(failedToken: String?): Boolean {
        val account = currentAccount ?: return false
        val current = accessToken
        if (failedToken != null && current != null && current != failedToken) {
            return true
        }
        if (nowMs() < oauthRateLimitUntilMs) {
            return false
        }

        val activeRefresh = refreshToken?.takeIf { it.isNotBlank() }
        if (activeRefresh != null) {
            when (tryRefreshWithRefreshToken(account, activeRefresh)) {
                TokenAttemptStatus.Refreshed -> return true
                TokenAttemptStatus.TransientFailure -> return false
                TokenAttemptStatus.Rejected -> clearDeadRefreshToken(account.id, activeRefresh)
            }
        }

        val savedAuth = authToken?.takeIf { it.isNotBlank() }
        if (savedAuth != null) {
            return when (tryReauthorizeWithAuthToken(account, savedAuth)) {
                TokenAttemptStatus.Refreshed -> true
                TokenAttemptStatus.TransientFailure -> false
                TokenAttemptStatus.Rejected -> {
                    handleSessionExpired(account.id)
                    false
                }
            }
        }

        handleSessionExpired(account.id)
        return false
    }

    private suspend fun tryRefreshWithRefreshToken(
        account: Account,
        activeRefresh: String,
    ): TokenAttemptStatus {
        val body = PkceUtils.formUrlEncode(
            listOf(
                "client_id" to OAUTH_CLIENT_ID,
                "grant_type" to "refresh_token",
                "refresh_token" to activeRefresh,
            ),
        )
        val result = try {
            val response = http.post(OAUTH_TOKEN_URL) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                header(HttpHeaders.Accept, "application/json")
                setBody(TextContent(body, ContentType.Application.FormUrlEncoded))
            }
            response to response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("Discord token refresh network error: ${t.message}")
            return TokenAttemptStatus.TransientFailure
        }

        val response = result.first
        val rawBody = result.second
        if (response.status.value == 429) {
            recordOAuthRateLimit(response, rawBody)
            return TokenAttemptStatus.TransientFailure
        }
        if (!response.status.isSuccess()) {
            val oauthErr = decodeErrorOrNull(rawBody)
            val invalidGrant = response.status.value == 401 ||
                    oauthErr?.error.equals("invalid_grant", ignoreCase = true) ||
                    oauthErr?.error.equals("invalid_token", ignoreCase = true)
            if (invalidGrant) {
                return TokenAttemptStatus.Rejected
            }
            log.warn(
                "Discord token refresh failed with HTTP ${response.status.value}: " +
                        (oauthErr?.error ?: rawBody.take(120)),
            )
            return TokenAttemptStatus.TransientFailure
        }

        val parsed =
            decodeTokenResponseOrNull(rawBody) ?: return TokenAttemptStatus.TransientFailure
        val newAccess = parsed.accessToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: return TokenAttemptStatus.TransientFailure
        if (currentAccount?.id != account.id) return TokenAttemptStatus.TransientFailure

        val newRefresh = parsed.refreshToken?.trim()?.takeIf { it.isNotEmpty() } ?: activeRefresh
        val newExpires = parsed.expiresIn?.takeIf { it > 0L }?.let { nowMs() + it * 1_000L }
        return saveTokensSafely(account, authToken, newAccess, newRefresh, newExpires)
    }

    private suspend fun tryReauthorizeWithAuthToken(
        account: Account,
        savedAuth: String,
    ): TokenAttemptStatus {
        val pkce = PkceUtils.generateChallenge()
        val query = buildAuthorizeQuery(pkce)
        val result = try {
            val response = postPreMidAuthorize(savedAuth, query)
            response to response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("Automatic Discord PreMiD re-auth network error: ${t.message}")
            return TokenAttemptStatus.TransientFailure
        }

        val response = result.first
        val rawBody = result.second
        if (response.status.value == 401 || response.status.value == 403) {
            return TokenAttemptStatus.Rejected
        }
        if (response.status.value == 429) {
            recordOAuthRateLimit(response, rawBody)
            return TokenAttemptStatus.TransientFailure
        }
        if (!response.status.isSuccess()) {
            log.warn(
                "Automatic Discord PreMiD re-auth failed (HTTP ${response.status.value}): ${
                    rawBody.take(
                        120
                    )
                }"
            )
            return TokenAttemptStatus.TransientFailure
        }

        val code =
            parseAuthorizedCode(rawBody, pkce.state) ?: return TokenAttemptStatus.TransientFailure
        val tokenResp = try {
            exchangeAuthorizationCode(code, pkce.codeVerifier)
        } catch (e: CancellationException) {
            throw e
        } catch (e: EchoException) {
            val err = e.error
            if (err is EchoError.RateLimited) {
                recordOAuthRateLimitMs(err.retryAfterMs)
            }
            log.warn("Discord PreMiD token exchange failed during re-auth: ${e.message}")
            return TokenAttemptStatus.TransientFailure
        } catch (t: Throwable) {
            log.warn("Discord PreMiD token exchange failed during re-auth: ${t.message}")
            return TokenAttemptStatus.TransientFailure
        }

        val newAccess = tokenResp.accessToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: return TokenAttemptStatus.TransientFailure
        if (currentAccount?.id != account.id) return TokenAttemptStatus.TransientFailure

        val newRefresh = tokenResp.refreshToken?.trim()?.takeIf { it.isNotEmpty() }
        val newExpires = tokenResp.expiresIn?.takeIf { it > 0L }?.let { nowMs() + it * 1_000L }
        return saveTokensSafely(account, savedAuth, newAccess, newRefresh, newExpires)
    }

    private suspend fun saveTokensSafely(
        account: Account,
        userAuthToken: String?,
        access: String,
        refresh: String?,
        expiresAt: Long?,
    ): TokenAttemptStatus = try {
        saveTokens(account, userAuthToken, access, refresh, expiresAt)
        TokenAttemptStatus.Refreshed
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("Failed saving refreshed Discord credentials: ${t.message}")
        TokenAttemptStatus.TransientFailure
    }

    private suspend fun authorizeAndExchange(userAuthToken: String): OAuthTokenResponse {
        val pkce = PkceUtils.generateChallenge()
        val query = buildAuthorizeQuery(pkce)
        val result = executeAuthRequest("Discord authorization") {
            postPreMidAuthorize(userAuthToken, query)
        }
        val response = result.first
        val rawBody = result.second
        val status = response.status.value
        if (status == 401 || status == 403) {
            throw EchoError.Unauthorized.asException("Discord rejected the login token. Please sign in again.")
        }
        if (status == 429) {
            val retryMs = parseRetryAfterMs(response, rawBody)
            throw EchoError.RateLimited(retryAfterMs = retryMs).asException(
                "Discord rate-limited authorization. Please try again shortly.",
            )
        }
        if (status in 500..599) {
            throw EchoError.Network(
                statusCode = status,
                message = "Discord authorization service unavailable (HTTP $status).",
            ).asException()
        }
        if (!response.status.isSuccess()) {
            throw EchoError.LoginRequired.asException(
                "Automatic Discord PreMiD authorization failed (HTTP $status).",
            )
        }
        val code = parseAuthorizedCode(rawBody, pkce.state)
            ?: throw EchoError.LoginRequired.asException(
                "Discord authorization response did not contain a valid authorization code.",
            )
        return exchangeAuthorizationCode(code, pkce.codeVerifier)
    }

    private suspend fun postPreMidAuthorize(userAuthToken: String, query: String): HttpResponse =
        http.post("$OAUTH_AUTHORIZE_API_URL?$query") {
            header(HttpHeaders.Authorization, userAuthToken)
            header(HttpHeaders.UserAgent, WEB_USER_AGENT)
            header(HttpHeaders.Accept, "*/*")
            header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
            header(HttpHeaders.Origin, DISCORD_ORIGIN)
            header(HttpHeaders.Referrer, "$OAUTH_AUTHORIZE_WEB_URL?$query")
            header("X-Discord-Locale", "en-US")
            header("X-Discord-Timezone", "UTC")
            header("X-Super-Properties", WEB_SUPER_PROPERTIES)
            header("Sec-Fetch-Dest", "empty")
            header("Sec-Fetch-Mode", "cors")
            header("Sec-Fetch-Site", "same-origin")
            setBody(
                TextContent(
                    json.encodeToString(OAuthAuthorizeRequest(authorize = true)),
                    ContentType.Application.Json
                )
            )
        }

    private fun parseAuthorizedCode(rawBody: String, expectedState: String): String? {
        val location = try {
            json.decodeFromString<OAuthAuthorizeResponse>(rawBody).location?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        } ?: return null

        val params = PkceUtils.parseQueryParameters(location)
        val returnedState = params["state"]?.trim()
        if (returnedState.isNullOrEmpty() || returnedState != expectedState) {
            return null
        }
        return params["code"]?.trim()?.takeIf { it.isNotEmpty() }
    }

    private suspend fun exchangeAuthorizationCode(
        code: String,
        codeVerifier: String
    ): OAuthTokenResponse {
        val body = PkceUtils.formUrlEncode(
            listOf(
                "client_id" to OAUTH_CLIENT_ID,
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to REDIRECT_URI,
                "code_verifier" to codeVerifier,
            ),
        )
        val result = executeAuthRequest("Discord token exchange") {
            http.post(OAUTH_TOKEN_URL) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                header(HttpHeaders.Accept, "application/json")
                setBody(TextContent(body, ContentType.Application.FormUrlEncoded))
            }
        }
        val response = result.first
        val rawBody = result.second
        val status = response.status.value
        if (status == 429) {
            val retryMs = parseRetryAfterMs(response, rawBody)
            throw EchoError.RateLimited(retryAfterMs = retryMs).asException(
                "Discord rate-limited token exchange. Please try again shortly.",
            )
        }
        if (status in 500..599) {
            throw EchoError.Network(
                statusCode = status,
                message = "Discord token exchange service unavailable (HTTP $status).",
            ).asException()
        }
        if (!response.status.isSuccess()) {
            val oauthErr = decodeErrorOrNull(rawBody)
            val detail = oauthErr?.errorDescription ?: oauthErr?.error ?: "HTTP $status"
            throw EchoError.LoginRequired.asException("Discord token exchange failed: $detail")
        }
        return try {
            json.decodeFromString<OAuthTokenResponse>(rawBody)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw EchoError.LoginRequired.asException(
                "Discord returned an invalid OAuth2 token response.",
                cause = t,
            )
        }
    }

    private suspend fun fetchCurrentUser(bearerToken: String): DiscordUser {
        val result = executeAuthRequest("Discord user profile fetch") {
            http.get(USERS_ME_URL) {
                header(HttpHeaders.UserAgent, USER_AGENT)
                header(HttpHeaders.Accept, "application/json")
                header(HttpHeaders.Authorization, "Bearer $bearerToken")
            }
        }
        val response = result.first
        val rawBody = result.second
        val status = response.status.value
        if (status == 401) {
            throw EchoError.Unauthorized.asException("Discord rejected the OAuth2 access token.")
        }
        if (status == 429) {
            val retryMs = parseRetryAfterMs(response, rawBody)
            throw EchoError.RateLimited(retryAfterMs = retryMs).asException(
                "Discord rate-limited profile lookup. Please try again shortly.",
            )
        }
        if (!response.status.isSuccess()) {
            throw EchoError.Network(
                statusCode = status,
                message = "Failed to fetch Discord user profile (HTTP $status)",
            ).asException()
        }
        return try {
            json.decodeFromString<DiscordUser>(rawBody)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw EchoError.Network(
                statusCode = status,
                message = "Discord returned an invalid user profile response.",
            ).asException(cause = t)
        }
    }

    private suspend fun executeAuthRequest(
        label: String,
        block: suspend () -> HttpResponse,
    ): Pair<HttpResponse, String> = try {
        val response = block()
        response to response.bodyAsText()
    } catch (e: CancellationException) {
        throw e
    } catch (e: EchoException) {
        throw e
    } catch (t: Throwable) {
        throw EchoError.Network(message = "$label failed: ${t.message ?: "network error"}")
            .asException(cause = t)
    }

    private fun parseRetryAfterMs(response: HttpResponse, rawBody: String): Long? {
        val headerSeconds = response.headers[HttpHeaders.RetryAfter]
            ?.trim()
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 }
        val bodySeconds = decodeRateLimitSeconds(rawBody)
            ?.takeIf { it.isFinite() && it > 0.0 }
        val seconds = headerSeconds ?: bodySeconds ?: return null
        return ceil(seconds.coerceIn(1.0, MAX_OAUTH_RATE_LIMIT_SECONDS) * 1_000.0).toLong()
    }

    private fun recordOAuthRateLimit(response: HttpResponse, rawBody: String) {
        recordOAuthRateLimitMs(parseRetryAfterMs(response, rawBody))
    }

    private fun recordOAuthRateLimitMs(retryAfterMs: Long?) {
        val waitMs = (retryAfterMs ?: DEFAULT_OAUTH_RATE_LIMIT_MS)
            .coerceIn(1_000L, MAX_OAUTH_RATE_LIMIT_MS)
        oauthRateLimitUntilMs = nowMs() + waitMs
    }

    private fun extractAuthToken(result: WebViewResult): String? {
        val candidates = buildList {
            result.messages.asReversed().forEach { add(it) }
            result.jsResult?.let { add(it) }
        }
        for (raw in candidates) {
            val cleaned = unwrapTokenString(raw)
            if (cleaned != null) return cleaned
        }
        return null
    }

    internal fun unwrapTokenString(raw: String): String? {
        var value = raw.trim()
        if (value.isEmpty() || value == "null" || value == "undefined") return null
        repeat(2) {
            if (value.startsWith('"') && value.endsWith('"') && value.length >= 2) {
                value = try {
                    json.decodeFromString<String>(value).trim()
                } catch (_: Throwable) {
                    value.trim('"').trim()
                }
            }
        }
        value = value.trim('"').trim()
        if (value.length < MIN_DISCORD_TOKEN_LENGTH) return null
        if (value == "null" || value == "undefined") return null
        if (value.any { it.code <= 0x20 || it.code == 0x7F || it.isWhitespace() }) return null
        return value
    }

    private suspend fun saveTokens(
        account: Account,
        userAuthToken: String?,
        access: String,
        refresh: String?,
        expiresAt: Long?,
    ) {
        currentAccount = account
        authToken = userAuthToken
        accessToken = access
        refreshToken = refresh
        expiresAtMs = expiresAt

        if (!userAuthToken.isNullOrBlank()) {
            credentials.put(authTokenKey(account.id), userAuthToken)
        } else {
            safeRemoveCredential(authTokenKey(account.id))
        }
        credentials.put(accessTokenKey(account.id), access)
        if (refresh != null) {
            credentials.put(refreshTokenKey(account.id), refresh)
        } else {
            safeRemoveCredential(refreshTokenKey(account.id))
        }
        if (expiresAt != null) {
            credentials.put(expiresAtKey(account.id), expiresAt.toString())
        } else {
            safeRemoveCredential(expiresAtKey(account.id))
        }
        bindBearerHeader(access)
    }

    private suspend fun clearDeadRefreshToken(accountId: String, rejectedToken: String) {
        if (currentAccount?.id == accountId && refreshToken == rejectedToken) {
            refreshToken = null
        }
        safeRemoveCredential(refreshTokenKey(accountId))
    }

    private suspend fun bindBearerHeader(access: String) {
        credentials.bindHttpHeader(
            name = AUTH_CREDENTIAL_NAME,
            headerName = HttpHeaders.Authorization,
            headerValue = "Bearer $access",
            allowedHosts = listOf("discord.com"),
        )
    }

    private suspend fun handleSessionExpired(accountId: String) {
        clearInMemoryTokens()
        removeStoredTokens(accountId)
        safeRemoveCredential(AUTH_CREDENTIAL_NAME)
        events.emit(
            ExtensionEvent.AuthStateChanged(
                accountId = accountId,
                requiresReauth = true,
                message = "Discord session expired. Please sign in again.",
            ),
        )
    }

    private fun clearInMemoryTokens() {
        authToken = null
        accessToken = null
        refreshToken = null
        expiresAtMs = null
    }

    private suspend fun removeStoredTokens(accountId: String) {
        safeRemoveCredential(authTokenKey(accountId))
        safeRemoveCredential(accessTokenKey(accountId))
        safeRemoveCredential(refreshTokenKey(accountId))
        safeRemoveCredential(expiresAtKey(accountId))
    }

    private suspend fun safeGetCredential(key: String): String? = try {
        credentials.get(key)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("Failed reading credential '$key': ${t.message}")
        null
    }

    private suspend fun safeRemoveCredential(key: String) {
        try {
            credentials.remove(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    private fun decodeErrorOrNull(raw: String): OAuthErrorResponse? = try {
        json.decodeFromString<OAuthErrorResponse>(raw)
    } catch (_: Throwable) {
        null
    }

    private fun decodeRateLimitSeconds(raw: String): Double? = try {
        json.decodeFromString<DiscordRateLimitResponse>(raw).retryAfterSeconds
    } catch (_: Throwable) {
        null
    }

    private suspend fun decodeTokenResponseOrNull(raw: String): OAuthTokenResponse? = try {
        json.decodeFromString<OAuthTokenResponse>(raw)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("Failed to parse Discord token refresh response: ${t.message}")
        null
    }

    companion object {
        const val DISCORD_ORIGIN = "https://discord.com"
        const val DISCORD_LOGIN_URL = "$DISCORD_ORIGIN/login"
        const val OAUTH_AUTHORIZE_WEB_URL = "$DISCORD_ORIGIN/oauth2/authorize"
        const val OAUTH_CLIENT_ID = "503557087041683458"
        const val REDIRECT_URI = "https://login.premid.app"
        const val OAUTH_SCOPES = "identify activities.write"
        const val DISCORD_API_V10 = "$DISCORD_ORIGIN/api/v10"
        const val OAUTH_AUTHORIZE_API_URL = "$DISCORD_API_V10/oauth2/authorize"
        const val OAUTH_TOKEN_URL = "$DISCORD_API_V10/oauth2/token"
        const val USERS_ME_URL = "$DISCORD_API_V10/users/@me"
        const val AUTH_CREDENTIAL_NAME = "discord_oauth"
        const val USER_AGENT = "EchoDiscordRPC/1.0.1 (+https://github.com/brahmkshatriya/echo-discord)"
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

        private const val WEB_SUPER_PROPERTIES_JSON =
            """{"os":"Windows","browser":"Chrome","device":"","system_locale":"en-US","browser_user_agent":"$WEB_USER_AGENT","browser_version":"136.0.0.0","os_version":"10","referrer":"","referring_domain":"","referrer_current":"","referring_domain_current":"","release_channel":"stable","client_build_number":398000,"client_event_source":null}"""

        val WEB_SUPER_PROPERTIES: String =
            PkceUtils.base64Standard(WEB_SUPER_PROPERTIES_JSON.encodeToByteArray())

        private const val PROACTIVE_REFRESH_BUFFER_MS = 120_000L
        private const val MIN_DISCORD_TOKEN_LENGTH = 50
        private const val DEFAULT_OAUTH_RATE_LIMIT_MS = 5_000L
        private const val MAX_OAUTH_RATE_LIMIT_SECONDS = 120.0
        private const val MAX_OAUTH_RATE_LIMIT_MS = 120_000L

        val TOKEN_CAPTURE_USER_SCRIPT: String = """
            (() => {
              if (window.__echoDiscordHookInstalled) return;
              window.__echoDiscordHookInstalled = true;

              const unwrapToken = (raw) => {
                if (typeof raw !== 'string') return null;
                let value = raw.trim();
                if (!value || value === 'null' || value === 'undefined') return null;
                try {
                  const parsed = JSON.parse(value);
                  if (typeof parsed === 'string') value = parsed.trim();
                } catch (_) {}
                value = value.replace(/^"+|"+$/g, '').trim();
                if (value.length < $MIN_DISCORD_TOKEN_LENGTH) return null;
                if (/[\x00-\x20\x7f\s]/.test(value)) return null;
                return value;
              };

              const isOnLoginPage = () => {
                try {
                  const path = (window.location && window.location.pathname) || '';
                  return path === '/login' || path.indexOf('/login/') === 0;
                } catch (_) {
                  return false;
                }
              };

              const extractAuthHeader = (headers) => {
                if (!headers) return null;
                try {
                  if (typeof headers.get === 'function') {
                    return unwrapToken(headers.get('Authorization') || headers.get('authorization'));
                  }
                  if (Array.isArray(headers)) {
                    for (let i = 0; i < headers.length; i++) {
                      const pair = headers[i];
                      if (pair && typeof pair[0] === 'string' && pair[0].toLowerCase() === 'authorization') {
                        return unwrapToken(String(pair[1]));
                      }
                    }
                    return null;
                  }
                  if (typeof headers === 'object') {
                    const keys = Object.keys(headers);
                    for (let i = 0; i < keys.length; i++) {
                      if (keys[i].toLowerCase() === 'authorization') {
                        return unwrapToken(String(headers[keys[i]]));
                      }
                    }
                  }
                } catch (_) {}
                return null;
              };

              const readViaIframe = () => {
                let frame = null;
                try {
                  frame = document.createElement('iframe');
                  frame.style.display = 'none';
                  (document.body || document.documentElement).appendChild(frame);
                  const storage = frame.contentWindow && frame.contentWindow.localStorage;
                  return storage ? unwrapToken(storage.getItem('token')) : null;
                } catch (_) {
                  return null;
                } finally {
                  if (frame && frame.parentNode) frame.parentNode.removeChild(frame);
                }
              };

              const readToken = () => {
                const cached = unwrapToken(window.__echoDiscordToken);
                if (cached) return cached;
                if (isOnLoginPage()) return null;
                try {
                  if (window.localStorage) {
                    const direct = unwrapToken(window.localStorage.getItem('token'));
                    if (direct) return direct;
                  }
                } catch (_) {}
                return readViaIframe();
              };

              const notifyIfReady = (candidate) => {
                if (window.__echoDiscordTokenSent) return;
                const direct = unwrapToken(candidate);
                if (direct) {
                  window.__echoDiscordToken = direct;
                }
                const token = direct || readToken();
                if (!token) return;
                window.__echoDiscordToken = token;
                if (window.webviewKmp && typeof window.webviewKmp.postMessage === 'function') {
                  try {
                    window.webviewKmp.postMessage(token);
                    window.__echoDiscordTokenSent = true;
                  } catch (_) {}
                }
              };

              try {
                const proto = window.Storage && window.Storage.prototype;
                if (proto) {
                  const origSetItem = proto.setItem;
                  if (typeof origSetItem === 'function') {
                    proto.setItem = function(key, value) {
                      if (key === 'token') {
                        const token = unwrapToken(String(value));
                        if (token) {
                          window.__echoDiscordToken = token;
                          notifyIfReady(token);
                        }
                      }
                      return origSetItem.apply(this, arguments);
                    };
                  }
                  const origRemoveItem = proto.removeItem;
                  if (typeof origRemoveItem === 'function') {
                    proto.removeItem = function(key) {
                      if (key === 'token' && !isOnLoginPage()) return;
                      return origRemoveItem.apply(this, arguments);
                    };
                  }
                }
              } catch (_) {}

              const origFetch = window.fetch;
              if (typeof origFetch === 'function') {
                window.fetch = function() {
                  const req = arguments[0];
                  const init = arguments[1];
                  const authHeader = extractAuthHeader(init && init.headers) ||
                    extractAuthHeader(req && req.headers);
                  const url = typeof req === 'string' ? req : (req && req.url ? req.url : '');
                  const resPromise = origFetch.apply(this, arguments);
                  try {
                    resPromise.then((res) => {
                      try {
                        if (res && res.ok) {
                          if (authHeader) {
                            notifyIfReady(authHeader);
                          }
                          if (url && url.indexOf('/auth/') !== -1) {
                            res.clone().json().then((body) => {
                              if (body && typeof body.token === 'string') {
                                notifyIfReady(body.token);
                              }
                            }).catch(() => {});
                          }
                        }
                      } catch (_) {}
                    }).catch(() => {});
                  } catch (_) {}
                  return resPromise;
                };
              }

              const origXhrOpen = XMLHttpRequest.prototype.open;
              const origXhrSetHeader = XMLHttpRequest.prototype.setRequestHeader;
              const origXhrSend = XMLHttpRequest.prototype.send;
              XMLHttpRequest.prototype.open = function(method, url) {
                this.__echoUrl = typeof url === 'string' ? url : '';
                this.__echoAuthHeader = null;
                return origXhrOpen.apply(this, arguments);
              };
              XMLHttpRequest.prototype.setRequestHeader = function(name, value) {
                try {
                  if (typeof name === 'string' && name.toLowerCase() === 'authorization') {
                    const tok = unwrapToken(String(value));
                    if (tok) this.__echoAuthHeader = tok;
                  }
                } catch (_) {}
                return origXhrSetHeader.apply(this, arguments);
              };
              XMLHttpRequest.prototype.send = function() {
                this.addEventListener('load', function() {
                  try {
                    if (this.status >= 200 && this.status < 300) {
                      if (this.__echoAuthHeader) {
                        notifyIfReady(this.__echoAuthHeader);
                      }
                      if (this.__echoUrl && this.__echoUrl.indexOf('/auth/') !== -1 && this.responseText) {
                        const body = JSON.parse(this.responseText);
                        if (body && typeof body.token === 'string') {
                          notifyIfReady(body.token);
                        }
                      }
                    }
                  } catch (_) {}
                });
                return origXhrSend.apply(this, arguments);
              };

              const timer = setInterval(() => {
                if (window.__echoDiscordTokenSent) {
                  clearInterval(timer);
                  return;
                }
                notifyIfReady(null);
              }, 200);
              notifyIfReady(null);
            })();
        """.trimIndent()

        val TOKEN_READ_STOP_SCRIPT: String = """
            (() => {
              if (typeof window.__echoDiscordToken === 'string' && window.__echoDiscordToken.length >= $MIN_DISCORD_TOKEN_LENGTH) {
                return window.__echoDiscordToken;
              }
              try {
                const path = (window.location && window.location.pathname) || '';
                if (path === '/login' || path.indexOf('/login/') === 0) return null;
              } catch (_) {}
              try {
                if (window.localStorage) {
                  const direct = window.localStorage.getItem('token');
                  if (direct) return direct;
                }
              } catch (_) {}
              let frame = null;
              try {
                frame = document.createElement('iframe');
                frame.style.display = 'none';
                (document.body || document.documentElement).appendChild(frame);
                const storage = frame.contentWindow && frame.contentWindow.localStorage;
                return storage ? storage.getItem('token') : null;
              } catch (_) {
                return null;
              } finally {
                if (frame && frame.parentNode) frame.parentNode.removeChild(frame);
              }
            })()
        """.trimIndent()

        fun buildAuthorizeQuery(pkce: PkceChallenge): String =
            PkceUtils.formUrlEncode(
                listOf(
                    "client_id" to OAUTH_CLIENT_ID,
                    "response_type" to "code",
                    "redirect_uri" to REDIRECT_URI,
                    "scope" to OAUTH_SCOPES,
                    "code_challenge" to pkce.codeChallenge,
                    "code_challenge_method" to "S256",
                    "state" to pkce.state,
                ),
            )

        private fun authTokenKey(accountId: String) = "discord:$accountId:auth_token"
        private fun accessTokenKey(accountId: String) = "discord:$accountId:access_token"
        private fun refreshTokenKey(accountId: String) = "discord:$accountId:refresh_token"
        private fun expiresAtKey(accountId: String) = "discord:$accountId:expires_at_ms"
    }
}
