package dev.brahmkshatriya.echo.extension.discord

import kotlin.io.encoding.Base64
import kotlin.random.Random

internal data class PkceChallenge(
    val codeVerifier: String,
    val codeChallenge: String,
    val state: String,
)

internal object PkceUtils {
    private const val VERIFIER_CHARS =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    private const val STATE_CHARS =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private const val HEX_CHARS = "0123456789abcdef"

    private val BASE64_URL_NO_PAD = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    private val SHA256_K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )

    fun generateChallenge(random: Random = Random.Default): PkceChallenge {
        val verifier = randomChars(VERIFIER_CHARS, 64, random)
        val challenge = deriveS256Challenge(verifier)
        val state = randomChars(STATE_CHARS, 32, random)
        return PkceChallenge(
            codeVerifier = verifier,
            codeChallenge = challenge,
            state = state,
        )
    }

    fun deriveS256Challenge(codeVerifier: String): String =
        base64UrlNoPad(sha256(codeVerifier.encodeToByteArray()))

    fun sha256Hex(input: ByteArray): String {
        val digest = sha256(input)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return out.concatToString()
    }

    fun sha256(input: ByteArray): ByteArray {
        val padded = padSha256Message(input)
        val h = intArrayOf(
            0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(),
            0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19,
        )
        val w = IntArray(64)
        var offset = 0
        while (offset < padded.size) {
            compressBlock(padded, offset, h, w)
            offset += 64
        }
        return encodeDigest(h)
    }

    fun base64UrlNoPad(bytes: ByteArray): String = BASE64_URL_NO_PAD.encode(bytes)

    fun base64Standard(bytes: ByteArray): String = Base64.encode(bytes)

    fun encodeQueryComponent(value: String): String {
        val bytes = value.encodeToByteArray()
        val sb = StringBuilder(bytes.size)
        for (byte in bytes) {
            val c = byte.toInt() and 0xFF
            if (isUnreservedUrlByte(c)) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_CHARS[c ushr 4].uppercaseChar())
                sb.append(HEX_CHARS[c and 0x0F].uppercaseChar())
            }
        }
        return sb.toString()
    }

    fun decodeQueryComponent(value: String): String {
        val input = value.encodeToByteArray()
        val out = ByteArray(input.size)
        var outIndex = 0
        var i = 0
        while (i < input.size) {
            val byte = input[i]
            if (byte == '+'.code.toByte()) {
                out[outIndex++] = ' '.code.toByte()
                i++
            } else if (byte == '%'.code.toByte() && i + 2 < input.size) {
                val hi = hexDigit(input[i + 1])
                val lo = hexDigit(input[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out[outIndex++] = ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    out[outIndex++] = byte
                    i++
                }
            } else {
                out[outIndex++] = byte
                i++
            }
        }
        return out.decodeToString(0, outIndex)
    }

    fun formUrlEncode(params: List<Pair<String, String>>): String =
        params.joinToString("&") { pair ->
            "${encodeQueryComponent(pair.first)}=${encodeQueryComponent(pair.second)}"
        }

    fun parseQueryParameters(url: String): Map<String, String> {
        val queryStart = url.indexOf('?')
        if (queryStart < 0 || queryStart == url.lastIndex) return emptyMap()
        val fragmentStart = url.indexOf('#', startIndex = queryStart + 1)
        val rawQuery = if (fragmentStart >= 0) {
            url.substring(queryStart + 1, fragmentStart)
        } else {
            url.substring(queryStart + 1)
        }
        if (rawQuery.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key =
                if (eq >= 0) decodeQueryComponent(pair.substring(0, eq)) else decodeQueryComponent(
                    pair
                )
            val value = if (eq >= 0) decodeQueryComponent(pair.substring(eq + 1)) else ""
            if (key.isNotEmpty() && key !in result) {
                result[key] = value
            }
        }
        return result
    }

    private fun randomChars(alphabet: String, length: Int, random: Random): String =
        CharArray(length) { alphabet[random.nextInt(alphabet.length)] }.concatToString()

    private fun padSha256Message(input: ByteArray): ByteArray {
        val bitLen = input.size.toLong() * 8L
        val totalLen = ((input.size + 9 + 63) / 64) * 64
        val padded = ByteArray(totalLen)
        input.copyInto(padded)
        padded[input.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[totalLen - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
        }
        return padded
    }

    private fun compressBlock(padded: ByteArray, offset: Int, h: IntArray, w: IntArray) {
        for (i in 0 until 16) {
            val base = offset + i * 4
            w[i] = ((padded[base].toInt() and 0xFF) shl 24) or
                    ((padded[base + 1].toInt() and 0xFF) shl 16) or
                    ((padded[base + 2].toInt() and 0xFF) shl 8) or
                    (padded[base + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
            val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
            val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        var f = h[5]
        var g = h[6]
        var hh = h[7]
        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = hh + s1 + ch + SHA256_K[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj

            hh = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
        h[5] += f
        h[6] += g
        h[7] += hh
    }

    private fun encodeDigest(h: IntArray): ByteArray {
        val out = ByteArray(32)
        for (i in 0 until 8) {
            val word = h[i]
            out[i * 4] = (word ushr 24).toByte()
            out[i * 4 + 1] = (word ushr 16).toByte()
            out[i * 4 + 2] = (word ushr 8).toByte()
            out[i * 4 + 3] = word.toByte()
        }
        return out
    }

    private fun isUnreservedUrlByte(code: Int): Boolean =
        code in 'A'.code..'Z'.code ||
                code in 'a'.code..'z'.code ||
                code in '0'.code..'9'.code ||
                code == '-'.code ||
                code == '.'.code ||
                code == '_'.code ||
                code == '~'.code

    private fun hexDigit(byte: Byte): Int = when (val c = byte.toInt() and 0xFF) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }
}
