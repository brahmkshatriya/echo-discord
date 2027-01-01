package dev.brahmkshatriya.echo.extension.discord

import dev.brahmkshatriya.echo.dsl.EchoExtensions
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.PlaybackContext
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.TrackPlaybackDetails
import kotlin.coroutines.cancellation.CancellationException

internal data class CustomButtonConfig(
    val label: String = "",
    val url: String = "",
)

internal data class DiscordRpcPreferences(
    val activityType: ActivityType,
    val activityNameMode: String,
    val statusDisplayType: String,
    val showEchoIcon: Boolean,
    val selectedButtons: Set<String>,
    val useMusicUrl: Boolean,
    val pauseBehavior: String,
    val disabledExtensions: Set<String>,
    val customButton1: CustomButtonConfig = CustomButtonConfig(),
    val customButton2: CustomButtonConfig = CustomButtonConfig(),
) {
    fun normalizedDisabledIds(): Set<String> = disabledExtensions
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()
}

internal class DiscordActivityBuilder(
    private val platformKind: PlatformKind,
    private val extensions: EchoExtensions,
    private val imageUploader: ImageUploader,
) {
    private val extensionNameCache = linkedMapOf<String, String>()

    suspend fun resolveExtensionName(extensionId: String): String {
        extensionNameCache[extensionId]?.let { return it }
        val resolved = try {
            extensions.get(extensionId)?.info?.name?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (resolved != null) {
            cacheExtensionName(extensionId, resolved)
            return resolved
        }
        return extensionId
    }

    private fun cacheExtensionName(extensionId: String, name: String) {
        extensionNameCache.remove(extensionId)
        extensionNameCache[extensionId] = name
        while (extensionNameCache.size > MAX_EXTENSION_NAME_CACHE_SIZE) {
            val oldest = extensionNameCache.entries.firstOrNull()?.key ?: break
            extensionNameCache.remove(oldest)
        }
    }

    suspend fun isExtensionDisabled(extensionId: String, prefs: DiscordRpcPreferences): Boolean {
        val disabled = prefs.normalizedDisabledIds()
        if (disabled.isEmpty()) return false
        if (extensionId.lowercase() in disabled) return true
        val displayName = resolveExtensionName(extensionId).lowercase()
        return displayName in disabled
    }

    suspend fun build(
        details: TrackPlaybackDetails,
        isPlaying: Boolean,
        nowMs: Long,
        prefs: DiscordRpcPreferences,
    ): DiscordActivity {
        val track = details.track
        val artistsText = track.artists
            .map { it.name.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(", ")

        val activityName = resolveActivityName(details, prefs.activityNameMode)
        val trackUrl = resolveTargetUrl(details.extensionId, track, prefs.useMusicUrl)
        val firstArtist = track.artists.firstOrNull { it.name.isNotBlank() }
        val artistUrl =
            firstArtist?.let { resolveTargetUrl(details.extensionId, it, prefs.useMusicUrl) }
        val albumUrl =
            track.album?.let { resolveTargetUrl(details.extensionId, it, prefs.useMusicUrl) }

        val albumCover = track.album?.cover
        val largeImage = imageUploader.resolveCoverUrl(track.cover)
            ?: albumCover?.takeIf { it != track.cover }?.let { imageUploader.resolveCoverUrl(it) }
            ?: ImageUploader.EMPTY_IMG
        val largeText = sanitizeDiscordText(
            track.album?.title ?: extractContextTitle(details.context) ?: track.title,
        )
        val smallImage = if (prefs.showEchoIcon) {
            ImageUploader.smallStatusIcon(track.type, isPlaying)
        } else {
            null
        }
        val smallText = if (prefs.showEchoIcon) {
            if (isPlaying) APP_NAME else "Paused on $APP_NAME"
        } else {
            null
        }

        val timestamps = buildTimestamps(details, isPlaying, nowMs)
        val buttons = buildButtons(details, prefs, trackUrl, artistUrl, albumUrl)

        return DiscordActivity(
            applicationId = APP_ID,
            name = sanitizeDiscordText(activityName) ?: APP_NAME,
            platform = platformKind.toDiscordPlatform(),
            type = prefs.activityType.value,
            statusDisplayType = mapStatusDisplayType(prefs.statusDisplayType),
            details = sanitizeDiscordText(track.title),
            detailsUrl = trackUrl,
            state = sanitizeDiscordText(artistsText.ifBlank {
                track.album?.title ?: "Unknown Artist"
            }),
            stateUrl = artistUrl,
            assets = DiscordActivity.Assets(
                largeImage = largeImage,
                largeText = largeText,
                largeUrl = albumUrl ?: trackUrl,
                smallImage = smallImage,
                smallText = smallText,
                smallUrl = if (prefs.showEchoIcon) APP_URL else null,
            ),
            timestamps = timestamps,
            buttons = buttons.takeIf { it.isNotEmpty() },
        )
    }

    private fun buildTimestamps(
        details: TrackPlaybackDetails,
        isPlaying: Boolean,
        nowMs: Long,
    ): DiscordActivity.Timestamps? {
        if (!isPlaying) return null
        val duration = details.durationMs?.takeIf { it > 0L }
            ?: details.track.durationMs?.takeIf { it > 0L }
        val rawPos = details.positionMs.coerceAtLeast(0L)
        val clampedPos = if (duration != null) rawPos.coerceAtMost(duration) else rawPos
        val start = (nowMs - clampedPos).coerceAtLeast(0L)
        return DiscordActivity.Timestamps(
            start = start,
            end = duration?.let { start + it },
        )
    }

    private suspend fun resolveActivityName(details: TrackPlaybackDetails, mode: String): String =
        when (mode) {
            "extension" -> resolveExtensionName(details.extensionId)
            "context" -> extractContextTitle(details.context)
                ?: details.track.album?.title
                ?: APP_NAME

            "artist" -> details.track.artists.firstOrNull { it.name.isNotBlank() }?.name?.trim()
                ?: APP_NAME

            else -> APP_NAME
        }

    private fun buildButtons(
        details: TrackPlaybackDetails,
        prefs: DiscordRpcPreferences,
        trackUrl: String?,
        artistUrl: String?,
        albumUrl: String?,
    ): List<DiscordActivity.Button> {
        val result = mutableListOf<DiscordActivity.Button>()
        for (buttonKey in BUTTON_ORDER) {
            if (buttonKey !in prefs.selectedButtons) continue
            val button = createButton(buttonKey, details, prefs, trackUrl, artistUrl, albumUrl)
            if (button != null) {
                result += button
                if (result.size >= MAX_BUTTONS) break
            }
        }
        return result
    }

    private fun createButton(
        key: String,
        details: TrackPlaybackDetails,
        prefs: DiscordRpcPreferences,
        trackUrl: String?,
        artistUrl: String?,
        albumUrl: String?,
    ): DiscordActivity.Button? = when (key) {
        "play" -> {
            val url = trackUrl ?: return null
            val external = prefs.useMusicUrl && extractExternalUrl(details.track.extras) != null
            val label = if (external) "Listen" else "Play on $APP_NAME"
            makeButton(label, url)
        }

        "artist" -> {
            val artist = details.track.artists.firstOrNull { it.name.isNotBlank() } ?: return null
            val url = artistUrl ?: return null
            makeButton(artist.name, url)
        }

        "album" -> {
            val album = details.track.album ?: return null
            val url = albumUrl ?: return null
            makeButton(album.title, url)
        }

        "try_echo" -> makeButton("Try $APP_NAME", APP_URL)
        "custom_1" -> makeButton(prefs.customButton1.label, prefs.customButton1.url)
        "custom_2" -> makeButton(prefs.customButton2.label, prefs.customButton2.url)
        else -> null
    }

    private fun makeButton(label: String, url: String): DiscordActivity.Button? {
        val cleanLabel = sanitizeDiscordText(label, minLength = 1, maxLength = 32) ?: return null
        val cleanUrl = sanitizeDiscordUrl(url) ?: return null
        return DiscordActivity.Button(label = cleanLabel, url = cleanUrl)
    }

    private fun resolveTargetUrl(
        extensionId: String,
        item: MediaItem,
        useMusicUrl: Boolean
    ): String? {
        if (useMusicUrl) {
            extractExternalUrl(item.extras)?.let { return it }
        }
        return sanitizeDiscordUrl(buildEchoShareUrl(extensionId, item))
    }

    private fun buildEchoShareUrl(extensionId: String, item: MediaItem): String {
        val type = when (item) {
            is Track -> "track"
            is Album -> "album"
            is Artist -> "artist"
            is Playlist -> "playlist"
            is Radio -> "radio"
        }
        val safeExt = PkceUtils.encodeQueryComponent(extensionId)
        val safeId = PkceUtils.encodeQueryComponent(item.id)
        return "https://echo.brahmkshatriya.dev/share/$safeExt/$type/$safeId"
    }

    private fun extractExternalUrl(extras: Map<String, String>): String? {
        for (key in EXTERNAL_URL_KEYS) {
            val candidate = sanitizeDiscordUrl(extras[key])
            if (candidate != null) return candidate
        }
        return null
    }

    private fun extractContextTitle(context: PlaybackContext?): String? = when (context) {
        is PlaybackContext.Media -> context.item.title.takeIf { it.isNotBlank() }
        is PlaybackContext.Feed -> context.ref.title?.takeIf { it.isNotBlank() }
        is PlaybackContext.Search -> context.query.takeIf { it.isNotBlank() }
        is PlaybackContext.Home -> context.tab?.title?.takeIf { it.isNotBlank() }
        is PlaybackContext.Library -> context.tab?.title?.takeIf { it.isNotBlank() }
        PlaybackContext.Queue, null -> null
    }

    private fun mapStatusDisplayType(key: String): Int = when (key) {
        "track" -> 2
        "artist" -> 1
        else -> 0
    }

    companion object {
        const val APP_ID = "1135077904435396718"
        const val APP_NAME = "Echo"
        const val APP_URL = "https://github.com/brahmkshatriya/echo"

        private const val MAX_BUTTONS = 2
        private const val MAX_EXTENSION_NAME_CACHE_SIZE = 64
        private val BUTTON_ORDER = listOf("play", "artist", "album", "custom_1", "custom_2", "try_echo")
        private val EXTERNAL_URL_KEYS = listOf(
            "permalink_url",
            "share_url",
            "shareUrl",
            "web_url",
            "webUrl",
            "url",
            "link",
        )
    }
}

internal fun PlatformKind.toDiscordPlatform(): String = when (this) {
    PlatformKind.Android -> "android"
    PlatformKind.IOS -> "ios"
    PlatformKind.Linux,
    PlatformKind.Windows,
    PlatformKind.MacOS,
    PlatformKind.Web,
        -> "desktop"
}