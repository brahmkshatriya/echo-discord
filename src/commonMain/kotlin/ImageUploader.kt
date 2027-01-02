package dev.brahmkshatriya.echo.extension.discord

import dev.brahmkshatriya.echo.dsl.EchoImageProcessor
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.UnsupportedEchoImageProcessor
import dev.brahmkshatriya.echo.models.ImageFormat
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.Track
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class ImageUploader(
    private val http: HttpClient,
    private val imageProcessor: EchoImageProcessor = UnsupportedEchoImageProcessor,
    private val log: EchoLogger,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class TmpFilesResponse(
        val data: TmpFilesData? = null,
    )

    @Serializable
    private data class TmpFilesData(
        val url: String? = null,
    )

    private data class CacheEntry(
        val resolvedUrl: String,
        val expiresAtMs: Long,
    )

    private val cache = linkedMapOf<String, CacheEntry>()

    suspend fun resolveCoverUrl(source: ImageSource?): String? {
        if (source == null) return null
        return when (source) {
            is ImageSource.Url -> resolveUrlImage(source)
            is ImageSource.Bytes -> resolveBytesImage(source)
            is ImageSource.Uri,
            is ImageSource.Asset,
            is ImageSource.Custom,
            is ImageSource.HexColor,
                -> null
        }
    }

    private suspend fun resolveUrlImage(source: ImageSource.Url): String? {
        val sanitized = sanitizeDiscordUrl(source.url) ?: return null
        if (source.headers.isEmpty() && isPublicHttpUrl(sanitized)) {
            return sanitized
        }
        val cacheKey = buildUrlCacheKey(sanitized, source.headers)
        getCached(cacheKey)?.let { return it }

        val downloaded = downloadBytes(sanitized, source.headers) ?: return null
        val uploaded = uploadToTmpFiles(downloaded.first, downloaded.second) ?: return null
        putCached(cacheKey, uploaded)
        return uploaded
    }

    private suspend fun resolveBytesImage(source: ImageSource.Bytes): String? {
        if (source.data.isEmpty()) return null
        val cacheKey = "bytes:${PkceUtils.sha256Hex(source.data)}"
        getCached(cacheKey)?.let { return it }

        val mime = sanitizeMimeType(source.mimeType)
        val uploaded = uploadToTmpFiles(source.data, mime) ?: return null
        putCached(cacheKey, uploaded)
        return uploaded
    }

    private suspend fun downloadBytes(
        url: String,
        headers: Map<String, String>
    ): Pair<ByteArray, String>? {
        return try {
            val response = http.get(url) {
                for ((key, value) in headers) {
                    header(key, value)
                }
            }
            if (!response.status.isSuccess()) {
                log.warn("Failed to download cover image (HTTP ${response.status.value})")
                return null
            }
            val bytes = response.bodyAsBytes()
            if (bytes.isEmpty()) return null
            val mime = sanitizeMimeType(response.headers[HttpHeaders.ContentType])
            bytes to mime
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("Cover download failed: ${t.message}")
            null
        }
    }

    private class PreparedUpload(
        val bytes: ByteArray,
        val mimeType: String,
    )

    suspend fun uploadToTmpFiles(bytes: ByteArray, mimeType: String = DEFAULT_MIME_TYPE): String? {
        if (bytes.isEmpty()) return null
        val prepared = prepareUploadImage(bytes, mimeType)
        val boundary = "----EchoDiscordBoundary${PkceUtils.sha256Hex(prepared.bytes).take(16)}"
        val ext = extensionForMime(prepared.mimeType)
        val payload = buildMultipartBody(boundary, "cover.$ext", prepared.mimeType, prepared.bytes)
        val contentType = ContentType.MultiPart.FormData.withParameter("boundary", boundary)

        return try {
            val response = http.post(TMPFILES_UPLOAD_URL) {
                header(HttpHeaders.UserAgent, DiscordAuthManager.USER_AGENT)
                setBody(ByteArrayContent(payload, contentType))
            }
            if (!response.status.isSuccess()) {
                log.warn("tmpfiles.org upload failed (HTTP ${response.status.value})")
                return null
            }
            val parsed = json.decodeFromString<TmpFilesResponse>(response.bodyAsText())
            resolveTmpFilesDirectUrl(parsed.data?.url)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.warn("tmpfiles.org upload error: ${t.message}")
            null
        }
    }

    private suspend fun prepareUploadImage(bytes: ByteArray, mimeType: String): PreparedUpload {
        val cleanMime = sanitizeMimeType(mimeType)
        val reencoded = try {
            imageProcessor.reencode(
                bytes = bytes,
                format = ImageFormat.Jpeg,
                quality = COVER_JPEG_QUALITY,
                maxHeight = COVER_MAX_HEIGHT_PX,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log.debug("Cover image re-encode skipped: ${t.message}")
            null
        }
        if (reencoded != null && reencoded.bytes.isNotEmpty()) {
            return PreparedUpload(reencoded.bytes, sanitizeMimeType(reencoded.mimeType))
        }
        return PreparedUpload(bytes, cleanMime)
    }

    private suspend fun resolveTmpFilesDirectUrl(pageUrl: String?): String? {
        val cleanedPage = normalizeTmpFilesPageUrl(pageUrl) ?: return null
        if (cleanedPage.contains("tmpfiles.org/dl/", ignoreCase = true)) {
            return cleanedPage
        }
        val signedFromPage = fetchSignedTmpFilesUrl(cleanedPage)
        return signedFromPage ?: normalizeTmpFilesDirectUrl(cleanedPage)
    }

    private suspend fun fetchSignedTmpFilesUrl(pageUrl: String): String? = try {
        val response = http.get(pageUrl) {
            header(HttpHeaders.UserAgent, DiscordAuthManager.USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,*/*")
        }
        if (!response.status.isSuccess()) return null
        extractSignedTmpFilesUrl(response.bodyAsText())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun getCached(key: String): String? {
        val entry = cache[key] ?: return null
        if (nowMs() >= entry.expiresAtMs) {
            cache.remove(key)
            return null
        }
        return entry.resolvedUrl
    }

    private fun putCached(key: String, url: String) {
        cache.remove(key)
        cache[key] = CacheEntry(url, nowMs() + TMPFILES_CACHE_TTL_MS)
        while (cache.size > MAX_CACHE_ENTRIES) {
            val oldest = cache.entries.firstOrNull()?.key ?: break
            cache.remove(oldest)
        }
    }

    private fun buildUrlCacheKey(url: String, headers: Map<String, String>): String {
        val sorted = headers.entries.sortedBy { it.key.lowercase() }
            .joinToString("\n") { "${it.key.lowercase()}:${it.value}" }
        return "url:${PkceUtils.sha256Hex("$url\n$sorted".encodeToByteArray())}"
    }

    private fun buildMultipartBody(
        boundary: String,
        filename: String,
        mimeType: String,
        fileBytes: ByteArray,
    ): ByteArray {
        val cleanMime = sanitizeMimeType(mimeType)
        val preamble = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(filename)
                .append("\"\r\n")
            append("Content-Type: ").append(cleanMime).append("\r\n\r\n")
        }.encodeToByteArray()
        val epilogue = "\r\n--$boundary--\r\n".encodeToByteArray()
        val body = ByteArray(preamble.size + fileBytes.size + epilogue.size)
        preamble.copyInto(body, destinationOffset = 0)
        fileBytes.copyInto(body, destinationOffset = preamble.size)
        epilogue.copyInto(body, destinationOffset = preamble.size + fileBytes.size)
        return body
    }

    private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "png"
    }

    companion object {
        const val PLAY_MUSIC_IMG = "https://files.catbox.moe/122sa6.gif"
        const val PLAY_VIDEO_IMG = "https://files.catbox.moe/alhiwy.gif"
        const val PAUSE_IMG = "https://files.catbox.moe/0oe0zn.png"
        const val EMPTY_IMG = "https://files.catbox.moe/guplqo.png"
        const val TMPFILES_UPLOAD_URL = "https://tmpfiles.org/api/v1/upload"
        const val COVER_MAX_HEIGHT_PX = 256
        const val COVER_JPEG_QUALITY = 80

        private const val DEFAULT_MIME_TYPE = "image/png"
        private const val TMPFILES_CACHE_TTL_MS = 45L * 60L * 1_000L
        private const val MAX_CACHE_ENTRIES = 24
        private val MIME_SUBTYPE_REGEX = Regex("[a-z0-9.+-]{1,64}")
        private val SIGNED_TMPFILES_DL_REGEX = Regex(
            """https?://tmpfiles\.org/dl/[^"'\s<>]+""",
            RegexOption.IGNORE_CASE,
        )

        fun smallStatusIcon(trackType: Track.Type, isPlaying: Boolean): String = when {
            !isPlaying -> PAUSE_IMG
            trackType == Track.Type.Video ||
                    trackType == Track.Type.VideoSong ||
                    trackType == Track.Type.HorizontalVideo -> PLAY_VIDEO_IMG

            else -> PLAY_MUSIC_IMG
        }

        internal fun sanitizeMimeType(raw: String?): String {
            val base = raw
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                ?: return DEFAULT_MIME_TYPE
            if (!base.startsWith("image/")) return DEFAULT_MIME_TYPE
            val subtype = base.removePrefix("image/")
            if (!MIME_SUBTYPE_REGEX.matches(subtype)) return DEFAULT_MIME_TYPE
            return base
        }

        internal fun isPublicHttpUrl(url: String): Boolean {
            val trimmed = url.trim()
            val isHttp = trimmed.startsWith("https://", ignoreCase = true) ||
                    trimmed.startsWith("http://", ignoreCase = true)
            if (!isHttp) return false
            val host = extractHost(trimmed) ?: return false
            if (host.isEmpty()) return false
            if (':' in host) return !isPrivateIpv6(host)
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) {
                return false
            }
            if ('.' !in host) return false
            val ipv4 = parseIpv4(host)
            if (ipv4 != null) return !isPrivateIpv4(ipv4)
            return true
        }

        private fun extractHost(url: String): String? {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return null
            val afterScheme = url.substring(schemeEnd + 3)
            val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
            val authority =
                if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
            val hostPort = authority.substringAfterLast('@')
            if (hostPort.isEmpty()) return null
            if (hostPort.startsWith('[')) {
                val closing = hostPort.indexOf(']')
                if (closing <= 1) return null
                if (closing + 1 < hostPort.length && hostPort[closing + 1] != ':') return null
                return hostPort.substring(1, closing).lowercase()
            }
            return hostPort.substringBefore(':').lowercase().trimEnd('.')
        }

        private fun parseIpv4(host: String): IntArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
                val value = part.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                octets[i] = value
            }
            return octets
        }

        private fun isPrivateIpv4(octets: IntArray): Boolean {
            val a = octets[0]
            val b = octets[1]
            return a == 0 ||
                    a == 10 ||
                    a == 127 ||
                    (a == 100 && b in 64..127) ||
                    (a == 169 && b == 254) ||
                    (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168)
        }

        private fun isPrivateIpv6(rawHost: String): Boolean {
            val host = rawHost.substringBefore('%').lowercase()
            val h = expandIpv6OrNull(host) ?: return true
            if (h.all { it == 0 }) return true
            val firstSevenZero = (0..6).all { h[it] == 0 }
            if (firstSevenZero && h[7] == 1) return true
            if ((h[0] and 0xFE00) == 0xFC00) return true
            if ((h[0] and 0xFFC0) == 0xFE80) return true
            val isIpv4Mapped = (0..4).all { h[it] == 0 } && h[5] == 0xFFFF
            if (isIpv4Mapped) {
                val mapped = intArrayOf(h[6] ushr 8, h[6] and 0xFF, h[7] ushr 8, h[7] and 0xFF)
                return isPrivateIpv4(mapped)
            }
            return false
        }

        private fun expandIpv6OrNull(host: String): IntArray? {
            val compressedIdx = host.indexOf("::")
            if (compressedIdx >= 0) {
                if (host.indexOf("::", compressedIdx + 2) >= 0) return null
                val left = parseIpv6Segment(host.substring(0, compressedIdx), allowIpv4Tail = false)
                    ?: return null
                val right =
                    parseIpv6Segment(host.substring(compressedIdx + 2), allowIpv4Tail = true)
                        ?: return null
                val missing = 8 - left.size - right.size
                if (missing <= 0) return null
                val out = IntArray(8)
                left.copyInto(out, 0)
                right.copyInto(out, left.size + missing)
                return out
            }
            val groups = parseIpv6Segment(host, allowIpv4Tail = true) ?: return null
            if (groups.size != 8) return null
            return groups
        }

        private fun parseIpv6Segment(segment: String, allowIpv4Tail: Boolean): IntArray? {
            if (segment.isEmpty()) return IntArray(0)
            val tokens = segment.split(':')
            val out = mutableListOf<Int>()
            for (idx in tokens.indices) {
                val token = tokens[idx]
                if (token.isEmpty()) return null
                if (allowIpv4Tail && idx == tokens.lastIndex && '.' in token) {
                    val ipv4 = parseIpv4(token) ?: return null
                    out += (ipv4[0] shl 8) or ipv4[1]
                    out += (ipv4[2] shl 8) or ipv4[3]
                    continue
                }
                if (token.length > 4) return null
                val value = token.toIntOrNull(16) ?: return null
                if (value !in 0..0xFFFF) return null
                out += value
            }
            return out.toIntArray()
        }

        internal fun extractSignedTmpFilesUrl(html: String): String? {
            val match = SIGNED_TMPFILES_DL_REGEX.find(html)?.value ?: return null
            val https = if (match.startsWith("http://", ignoreCase = true)) {
                "https://" + match.substring(7)
            } else {
                match
            }
            return sanitizeDiscordUrl(https)
        }

        private fun normalizeTmpFilesPageUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val https = if (trimmed.startsWith("http://", ignoreCase = true)) {
                "https://" + trimmed.substring(7)
            } else {
                trimmed
            }
            return sanitizeDiscordUrl(https)
        }

        internal fun normalizeTmpFilesDirectUrl(raw: String?): String? {
            val https = normalizeTmpFilesPageUrl(raw) ?: return null
            val direct = if (https.contains("tmpfiles.org/dl/", ignoreCase = true)) {
                https
            } else {
                https.replaceFirst("tmpfiles.org/", "tmpfiles.org/dl/", ignoreCase = true)
            }
            return sanitizeDiscordUrl(direct)
        }
    }
}
