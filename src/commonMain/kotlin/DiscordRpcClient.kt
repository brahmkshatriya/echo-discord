package dev.brahmkshatriya.echo.extension.discord

import dev.brahmkshatriya.echo.dsl.EchoLogger
import io.ktor.client.HttpClient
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

internal class DiscordRpcClient(
    private val http: HttpClient,
    private val auth: DiscordAuthManager,
    private val log: EchoLogger,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    var activityToken: String? = null
        private set

    private var rateLimitUntilMs: Long = 0L

    fun canAttemptSyncNow(): Boolean = nowMs() >= rateLimitUntilMs

    suspend fun publishActivity(activity: DiscordActivity): Boolean {
        val currentMs = nowMs()
        if (currentMs < rateLimitUntilMs) {
            log.debug("Skipping Discord RPC update while rate-limited (${rateLimitUntilMs - currentMs}ms left)")
            return false
        }
        val tokenBefore = auth.ensureFreshAccessToken() ?: return false
        return postHeadlessSession(
            activity,
            allowRefresh = true,
            allowTokenReset = true,
            tokenUsed = tokenBefore
        )
    }

    suspend fun clearSession(): Boolean {
        val active = activityToken ?: return true
        if (!auth.isSignedIn) return false

        val accountIdBefore = auth.currentAccount?.id ?: return false
        val tokenBefore = auth.ensureFreshAccessToken() ?: return false
        if (auth.currentAccount?.id != accountIdBefore) return false
        val body = json.encodeToString(HeadlessSessionDeleteRequest(token = active))
        val response = executeDiscordPost(HEADLESS_SESSIONS_DELETE_URL, body, tokenBefore) ?: return false

        val finalResponse =
            if (response.status.value == 401 && auth.refreshAccessToken(tokenBefore)) {
                if (auth.currentAccount?.id != accountIdBefore) return false
                val refreshed = auth.accessToken ?: return false
                executeDiscordPost(HEADLESS_SESSIONS_DELETE_URL, body, refreshed) ?: return false
            } else {
                response
            }

        if ((finalResponse.status.value == 401 || finalResponse.status.value == 403) &&
            auth.currentAccount?.id == accountIdBefore
        ) {
            auth.handleSessionExpired(accountIdBefore)
            return false
        }
        return handleDeleteResponse(finalResponse, active, accountIdBefore)
    }

    fun resetLocalSession(clearRateLimit: Boolean = false) {
        activityToken = null
        if (clearRateLimit) {
            rateLimitUntilMs = 0L
        }
    }

    private suspend fun handleDeleteResponse(
        response: HttpResponse,
        deletedToken: String,
        accountIdBefore: String,
    ): Boolean {
        val status = response.status.value
        if (response.status.isSuccess() || status == 400 || status == 404) {
            if (activityToken == deletedToken) {
                activityToken = null
            }
            return true
        }
        if (status == 429) {
            if (auth.currentAccount?.id == accountIdBefore) {
                recordRateLimit(response)
            }
            return false
        }
        log.warn("Failed to delete Discord headless session (HTTP $status)")
        return false
    }

    private suspend fun postHeadlessSession(
        activity: DiscordActivity,
        allowRefresh: Boolean,
        allowTokenReset: Boolean,
        tokenUsed: String,
    ): Boolean {
        val accountIdBeforeCall = auth.currentAccount?.id ?: return false
        val existingSessionToken = activityToken
        val requestPayload = HeadlessSessionRequest(
            activities = listOf(activity),
            token = existingSessionToken,
        )
        val encoded = json.encodeToString(requestPayload)
        val response = executeDiscordPost(HEADLESS_SESSIONS_URL, encoded, tokenUsed) ?: return false

        return when (response.status.value) {
            in 200..299 -> handleSessionSuccess(response, accountIdBeforeCall)
            401 -> handleSessionUnauthorized(
                activity = activity,
                allowRefresh = allowRefresh,
                allowTokenReset = allowTokenReset,
                tokenUsed = tokenUsed,
                accountIdBeforeCall = accountIdBeforeCall,
            )

            403 -> {
                if (auth.currentAccount?.id == accountIdBeforeCall) {
                    auth.handleSessionExpired(accountIdBeforeCall)
                }
                false
            }

            429 -> {
                if (auth.currentAccount?.id == accountIdBeforeCall) {
                    recordRateLimit(response)
                }
                false
            }

            400, 404 -> handleSessionRejected(
                response = response,
                activity = activity,
                existingSessionToken = existingSessionToken,
                allowRefresh = allowRefresh,
                allowTokenReset = allowTokenReset,
                tokenUsed = tokenUsed,
                accountIdBeforeCall = accountIdBeforeCall,
            )

            else -> {
                val preview = safeReadBody(response).orEmpty().take(200)
                log.warn("Discord headless-sessions failed (HTTP ${response.status.value}): $preview")
                false
            }
        }
    }

    private suspend fun handleSessionSuccess(
        response: HttpResponse,
        accountIdBeforeCall: String,
    ): Boolean {
        val rawBody = safeReadBody(response) ?: return false
        if (auth.currentAccount?.id != accountIdBeforeCall) return false
        val parsed = decodeSessionResponse(rawBody)
        if (!parsed?.token.isNullOrBlank()) {
            activityToken = parsed.token
        }
        return true
    }

    private suspend fun handleSessionUnauthorized(
        activity: DiscordActivity,
        allowRefresh: Boolean,
        allowTokenReset: Boolean,
        tokenUsed: String,
        accountIdBeforeCall: String,
    ): Boolean {
        if (auth.currentAccount?.id != accountIdBeforeCall) return false
        if (allowRefresh && auth.refreshAccessToken(tokenUsed)) {
            if (auth.currentAccount?.id != accountIdBeforeCall) return false
            val refreshed = auth.accessToken ?: return false
            return postHeadlessSession(
                activity = activity,
                allowRefresh = false,
                allowTokenReset = allowTokenReset,
                tokenUsed = refreshed,
            )
        }
        if (!allowRefresh && auth.currentAccount?.id == accountIdBeforeCall) {
            auth.handleSessionExpired(accountIdBeforeCall)
        }
        log.warn("Discord headless-sessions returned 401 Unauthorized")
        return false
    }

    private suspend fun handleSessionRejected(
        response: HttpResponse,
        activity: DiscordActivity,
        existingSessionToken: String?,
        allowRefresh: Boolean,
        allowTokenReset: Boolean,
        tokenUsed: String,
        accountIdBeforeCall: String,
    ): Boolean {
        if (auth.currentAccount?.id != accountIdBeforeCall) return false
        if (existingSessionToken != null && allowTokenReset) {
            log.debug("Resetting expired Discord headless-session token after HTTP ${response.status.value}")
            if (activityToken == existingSessionToken) {
                activityToken = null
            }
            return postHeadlessSession(
                activity = activity,
                allowRefresh = allowRefresh,
                allowTokenReset = false,
                tokenUsed = tokenUsed,
            )
        }
        val preview = safeReadBody(response).orEmpty().take(200)
        log.warn("Discord headless-sessions rejected activity (HTTP ${response.status.value}): $preview")
        return false
    }

    private suspend fun executeDiscordPost(
        url: String,
        jsonBody: String,
        bearerToken: String,
    ): HttpResponse? = try {
        http.post(url) {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
            header(HttpHeaders.UserAgent, DiscordAuthManager.USER_AGENT)
            header(HttpHeaders.Accept, "application/json")
            setBody(TextContent(jsonBody, ContentType.Application.Json))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("Discord API request failed: ${t.message}")
        null
    }

    private suspend fun safeReadBody(response: HttpResponse): String? = try {
        response.bodyAsText()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("Failed reading Discord API response body: ${t.message}")
        null
    }

    private suspend fun recordRateLimit(response: HttpResponse) {
        val headerSeconds = response.headers[HttpHeaders.RetryAfter]
            ?.trim()
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 }
        val rawBody = safeReadBody(response).orEmpty()
        val bodySeconds = decodeRateLimitSeconds(rawBody)
            ?.takeIf { it.isFinite() && it > 0.0 }
        val waitSeconds = (headerSeconds ?: bodySeconds ?: DEFAULT_RATE_LIMIT_SECONDS)
            .coerceIn(1.0, MAX_RATE_LIMIT_SECONDS)
        val waitMs = ceil(waitSeconds * 1_000.0).toLong()
        rateLimitUntilMs = nowMs() + waitMs
        log.warn("Discord rate-limited headless-sessions; cooling down for ${waitMs}ms")
    }

    private fun decodeRateLimitSeconds(raw: String): Double? = try {
        json.decodeFromString<DiscordRateLimitResponse>(raw).retryAfterSeconds
    } catch (_: Throwable) {
        null
    }

    private fun decodeSessionResponse(raw: String): HeadlessSessionResponse? = try {
        json.decodeFromString<HeadlessSessionResponse>(raw)
    } catch (_: Throwable) {
        null
    }

    companion object {
        const val HEADLESS_SESSIONS_URL =
            "${DiscordAuthManager.DISCORD_API_V10}/users/@me/headless-sessions"
        const val HEADLESS_SESSIONS_DELETE_URL = "$HEADLESS_SESSIONS_URL/delete"

        internal const val PROGRESS_POLL_INTERVAL_MS = 15_000L
        internal const val KEEPALIVE_INTERVAL_MS = 15L * 60L * 1_000L
        private const val DEFAULT_RATE_LIMIT_SECONDS = 5.0
        private const val MAX_RATE_LIMIT_SECONDS = 120.0
    }
}
