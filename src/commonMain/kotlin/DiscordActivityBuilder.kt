package dev.brahmkshatriya.echo.extension.discord

import dev.brahmkshatriya.echo.dsl.EchoExtensions
import dev.brahmkshatriya.echo.dsl.RemoteExtension
import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.Capability
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.PlatformKind
import dev.brahmkshatriya.echo.models.PlaybackContext
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.TrackPlaybackDetails
import kotlin.coroutines.cancellation.CancellationException

internal data class DiscordRpcPreferences(
    val activityType: ActivityType,
    val activityNameMode: String,
    val statusDisplayType: String,
    val showEchoIcon: Boolean,
    val selectedButtons: Set<String>,
    val useMusicUrl: Boolean,
    val pauseBehavior: String,
    val disabledExtensions: Set<String>,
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
    private data class TargetUrl(
        val url: String?,
        val isExternal: Boolean,
    )

    private val extensionNameCache = linkedMapOf<String, String>()
    private val shareUrlCache = linkedMapOf<String, String>()

    private suspend fun resolveRemoteExtension(extensionId: String): RemoteExtension? = try {
        extensions.get(extensionId)?.also { remote ->
            remote.info.name.trim().takeIf { it.isNotEmpty() }?.let { cacheExtensionName(extensionId, it) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    suspend fun resolveExtensionName(extensionId: String): String {
        extensionNameCache[extensionId]?.let { return it }
        val resolved = resolveRemoteExtension(extensionId)?.info?.name?.trim()?.takeIf { it.isNotEmpty() }
        if (resolved != null) {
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

    private fun cacheShareUrl(key: String, url: String) {
        shareUrlCache.remove(key)
        shareUrlCache[key] = url
        while (shareUrlCache.size > MAX_SHARE_URL_CACHE_SIZE) {
            val oldest = shareUrlCache.entries.firstOrNull()?.key ?: break
            shareUrlCache.remove(oldest)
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

        val remote = if (prefs.useMusicUrl) resolveRemoteExtension(details.extensionId) else null
        val activityName = resolveActivityName(details, prefs.activityNameMode)
        val trackUrl = resolveTargetUrl(details.extensionId, remote, track, prefs.useMusicUrl)
        val firstArtist = track.artists.firstOrNull { it.name.isNotBlank() }
        val artistUrl =
            firstArtist?.let { resolveTargetUrl(details.extensionId, remote, it, prefs.useMusicUrl) }
        val albumUrl =
            track.album?.let { resolveTargetUrl(details.extensionId, remote, it, prefs.useMusicUrl) }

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
        val buttons = buildButtons(details, prefs, trackUrl, artistUrl?.url, albumUrl?.url)

        return DiscordActivity(
            applicationId = APP_ID,
            name = sanitizeDiscordText(activityName) ?: APP_NAME,
            platform = platformKind.toDiscordPlatform(),
            type = prefs.activityType.value,
            statusDisplayType = mapStatusDisplayType(prefs.statusDisplayType),
            details = sanitizeDiscordText(track.title),
            detailsUrl = trackUrl.url,
            state = sanitizeDiscordText(artistsText.ifBlank {
                track.album?.title ?: "Unknown Artist"
            }),
            stateUrl = artistUrl?.url,
            assets = DiscordActivity.Assets(
                largeImage = largeImage,
                largeText = largeText,
                largeUrl = albumUrl?.url ?: trackUrl.url,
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
        trackUrl: TargetUrl,
        artistUrl: String?,
        albumUrl: String?,
    ): List<DiscordActivity.Button> {
        val result = mutableListOf<DiscordActivity.Button>()
        for (buttonKey in BUTTON_ORDER) {
            if (buttonKey !in prefs.selectedButtons) continue
            val button = createButton(buttonKey, details, trackUrl, artistUrl, albumUrl)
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
        trackUrl: TargetUrl,
        artistUrl: String?,
        albumUrl: String?,
    ): DiscordActivity.Button? = when (key) {
        "play" -> {
            val url = trackUrl.url ?: return null
            val label = if (trackUrl.isExternal) "Listen" else "Play on $APP_NAME"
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
        else -> null
    }

    private fun makeButton(label: String, url: String): DiscordActivity.Button? {
        val cleanLabel = sanitizeDiscordText(label, minLength = 1, maxLength = 32) ?: return null
        val cleanUrl = sanitizeDiscordUrl(url) ?: return null
        return DiscordActivity.Button(label = cleanLabel, url = cleanUrl)
    }

    private suspend fun resolveTargetUrl(
        extensionId: String,
        remote: RemoteExtension?,
        item: MediaItem,
        useMusicUrl: Boolean,
    ): TargetUrl {
        if (useMusicUrl) {
            resolveShareUrl(extensionId, remote, item)?.let {
                return TargetUrl(url = it, isExternal = true)
            }
        }
        return TargetUrl(
            url = sanitizeDiscordUrl(buildEchoShareUrl(extensionId, item)),
            isExternal = false,
        )
    }

    private suspend fun resolveShareUrl(
        extensionId: String,
        remote: RemoteExtension?,
        item: MediaItem,
    ): String? {
        val cacheKey = "$extensionId:${mediaTypeKey(item)}:${item.id}"
        shareUrlCache[cacheKey]?.let { return it }
        if (remote == null || Capability.Share !in remote.capabilities) return null
        val resolved = try {
            sanitizeDiscordUrl(remote.shareUrl(item))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (resolved != null) {
            cacheShareUrl(cacheKey, resolved)
        }
        return resolved
    }

    private fun mediaTypeKey(item: MediaItem): String = when (item) {
        is Track -> "track"
        is Album -> "album"
        is Artist -> "artist"
        is Playlist -> "playlist"
        is Radio -> "radio"
    }

    private fun buildEchoShareUrl(extensionId: String, item: MediaItem): String {
        val type = mediaTypeKey(item)
        val safeExt = PkceUtils.encodeQueryComponent(extensionId)
        val safeId = PkceUtils.encodeQueryComponent(item.id)
        return "https://echo.brahmkshatriya.dev/share/$safeExt/$type/$safeId"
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
        private const val MAX_SHARE_URL_CACHE_SIZE = 128
        private val BUTTON_ORDER = listOf("play", "artist", "album", "try_echo")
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