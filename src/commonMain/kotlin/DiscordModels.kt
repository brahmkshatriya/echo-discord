package dev.brahmkshatriya.echo.extension.discord

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal enum class ActivityType(val key: String, val value: Int, val label: String) {
    Listening("listening", 2, "Listening to [...]"),
    Watching("watching", 3, "Watching [...]"),
    Playing("playing", 0, "Playing [...]"),
    Competing("competing", 5, "Competing in [...]");

    companion object {
        fun fromKey(key: String?): ActivityType = entries.firstOrNull {
            it.key.equals(key, ignoreCase = true) || it.name.equals(
                key,
                ignoreCase = true
            )
        } ?: Listening
    }
}

@Serializable
internal data class DiscordActivity(
    @SerialName("application_id")
    val applicationId: String,
    val name: String,
    val platform: String,
    val type: Int,
    @SerialName("status_display_type")
    val statusDisplayType: Int? = null,
    val details: String? = null,
    @SerialName("details_url")
    val detailsUrl: String? = null,
    val state: String? = null,
    @SerialName("state_url")
    val stateUrl: String? = null,
    val assets: Assets? = null,
    val timestamps: Timestamps? = null,
    val buttons: List<Button>? = null,
) {
    @Serializable
    data class Assets(
        @SerialName("large_image")
        val largeImage: String? = null,
        @SerialName("large_text")
        val largeText: String? = null,
        @SerialName("large_url")
        val largeUrl: String? = null,
        @SerialName("small_image")
        val smallImage: String? = null,
        @SerialName("small_text")
        val smallText: String? = null,
        @SerialName("small_url")
        val smallUrl: String? = null,
    )

    @Serializable
    data class Button(
        val label: String,
        val url: String,
    )

    @Serializable
    data class Timestamps(
        val start: Long? = null,
        val end: Long? = null,
    )
}

@Serializable
internal data class HeadlessSessionRequest(
    val activities: List<DiscordActivity>,
    val token: String? = null,
)

@Serializable
internal data class HeadlessSessionDeleteRequest(
    val token: String,
)

@Serializable
internal data class HeadlessSessionResponse(
    val token: String? = null,
)

@Serializable
internal data class OAuthAuthorizeRequest(
    val authorize: Boolean,
)

@Serializable
internal data class OAuthAuthorizeResponse(
    val location: String? = null,
)

@Serializable
internal data class OAuthTokenResponse(
    @SerialName("access_token")
    val accessToken: String? = null,
    @SerialName("expires_in")
    val expiresIn: Long? = null,
    @SerialName("refresh_token")
    val refreshToken: String? = null,
)

@Serializable
internal data class OAuthErrorResponse(
    val error: String? = null,
    @SerialName("error_description")
    val errorDescription: String? = null,
)

@Serializable
internal data class DiscordUser(
    val id: String,
    val username: String,
    @SerialName("global_name")
    val globalName: String? = null,
    val avatar: String? = null,
) {
    fun displayName(): String = globalName?.trim()?.takeIf { it.isNotEmpty() } ?: username

    fun avatarUrl(): String? {
        val hash = avatar?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val ext = if (hash.startsWith("a_")) "gif" else "png"
        return "https://cdn.discordapp.com/avatars/$id/$hash.$ext?size=256"
    }
}

@Serializable
internal data class DiscordRateLimitResponse(
    @SerialName("retry_after")
    val retryAfterSeconds: Double? = null,
)

internal fun sanitizeDiscordText(
    raw: String?,
    minLength: Int = 2,
    maxLength: Int = 128,
): String? {
    val cleaned = raw
        ?.filterNot { it.code in 0x00..0x1F || it.code == 0x7F }
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    val capped = if (cleaned.length > maxLength) {
        var cut = (maxLength - 1).coerceAtLeast(0)
        if (cut > 0 && cleaned[cut - 1].isHighSurrogate()) {
            cut--
        }
        cleaned.substring(0, cut).trimEnd() + "…"
    } else {
        cleaned
    }
    return if (capped.length < minLength) {
        capped + "\u200B".repeat(minLength - capped.length)
    } else {
        capped
    }
}

internal fun sanitizeDiscordUrl(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.length > 512) return null
    val schemePrefixLen = when {
        trimmed.startsWith("https://", ignoreCase = true) -> 8
        trimmed.startsWith("http://", ignoreCase = true) -> 7
        else -> return null
    }
    if (trimmed.any { it.code <= 0x20 || it.code == 0x7F || it.isWhitespace() }) return null
    val afterScheme = trimmed.substring(schemePrefixLen)
    val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
    val authority = if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
    val hostPort = authority.substringAfterLast('@')
    if (hostPort.isEmpty()) return null
    val host = if (hostPort.startsWith('[')) {
        val closing = hostPort.indexOf(']')
        if (closing <= 1) return null
        if (closing + 1 < hostPort.length && hostPort[closing + 1] != ':') return null
        hostPort.substring(1, closing)
    } else {
        hostPort.substringBefore(':')
    }
    if (host.isEmpty()) return null
    return trimmed
}