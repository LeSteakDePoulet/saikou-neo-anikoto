package io.github.lesteakdepoulet.anikoto

import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object AnikotoCrypto {
    private const val MEGAPLAY_AES_KEY = "i?LMTAx0Q6,:}50U"
    private const val MEGAPLAY_AES_IV = "W0;27ToaUpl_P%'c"
    private const val MEGAPLAY_TOKEN_SECRET = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"

    private val FILE_JSON_REGEX = Regex(""""file"\s*:\s*"([^"]+)"""")
    private val TOKEN_PARAM_REGEX = Regex("""[?&]token=""", RegexOption.IGNORE_CASE)
    private val PATH_KEY_REGEX = Regex("""/([a-f0-9]{32})/([a-f0-9]{32})/""", RegexOption.IGNORE_CASE)

    private val EXCHANGE_KEY_1 = listOf("AP6GeR8H0lwUz1", "UAz8Gwl10P6ReH")
    private const val KEY_1 = "ItFKjuWokn4ZpB"
    private const val KEY_2 = "fOyt97QWFB3"
    private val EXCHANGE_KEY_2 = listOf("1majSlPQd2M5", "da1l2jSmP5QM")
    private val EXCHANGE_KEY_3 = listOf("CPYvHj09Au3", "0jHA9CPYu3v")
    private const val KEY_3 = "736y1uTJpBLUX"

    private val ORDER = listOf(
        "exchange" to EXCHANGE_KEY_1,
        "rc4" to listOf(KEY_1),
        "rc4" to listOf(KEY_2),
        "exchange" to EXCHANGE_KEY_2,
        "exchange" to EXCHANGE_KEY_3,
        "reverse" to emptyList(),
        "rc4" to listOf(KEY_3),
        "base64" to emptyList(),
    )

    fun vrfEncrypt(input: String): String {
        var vrf = input
        for ((op, args) in ORDER) {
            vrf = when (op) {
                "exchange" -> exchange(vrf, args[0], args[1])
                "rc4" -> base64UrlEncode(rc4(args[0].toByteArray(StandardCharsets.UTF_8), vrf.toByteArray(StandardCharsets.UTF_8)), pad = true)
                "reverse" -> vrf.reversed()
                "base64" -> base64UrlEncode(vrf.toByteArray(StandardCharsets.UTF_8), pad = true)
                else -> vrf
            }
        }
        return URLEncoder.encode(vrf, "UTF-8")
    }

    fun processMegaPlaySource(
        enc: String?,
        source: String?,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): String? {
        var m3u8: String? = null
        var wasDecrypted = false

        if (!enc.isNullOrBlank()) {
            try {
                val keyBytes = ByteArray(32)
                val keySrc = MEGAPLAY_AES_KEY.toByteArray(StandardCharsets.UTF_8)
                System.arraycopy(keySrc, 0, keyBytes, 0, keySrc.size.coerceAtMost(32))

                val iv = MEGAPLAY_AES_IV.toByteArray(StandardCharsets.UTF_8)
                val encrypted = base64Decode(enc)

                if (encrypted.isNotEmpty() && encrypted.size % 16 == 0) {
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        SecretKeySpec(keyBytes, "AES"),
                        IvParameterSpec(iv),
                    )
                    val json = String(cipher.doFinal(encrypted), StandardCharsets.UTF_8)
                    val fileMatch = FILE_JSON_REGEX.find(json)
                    if (fileMatch != null) {
                        m3u8 = fileMatch.groupValues[1]
                        wasDecrypted = true
                    }
                }
            } catch (_: Exception) {
                // Fall back to unencrypted source if present
            }
        }

        if (m3u8.isNullOrBlank()) {
            m3u8 = source
        }
        if (m3u8.isNullOrBlank()) return null

        if (!wasDecrypted || TOKEN_PARAM_REGEX.containsMatchIn(m3u8)) {
            return m3u8
        }

        val match = PATH_KEY_REGEX.find(m3u8) ?: return m3u8
        val pathKey = "${match.groupValues[1].lowercase()}/${match.groupValues[2].lowercase()}"
        val expiry = nowSeconds + 90
        val payload = "$expiry|$pathKey"

        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(MEGAPLAY_TOKEN_SECRET.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            val signatureBytes = mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
            val signature = base64UrlEncode(signatureBytes, pad = false)
            val payloadB64 = base64UrlEncode(payload.toByteArray(StandardCharsets.UTF_8), pad = false)
            val token = "$payloadB64.$signature"
            appendQueryParameter(m3u8, "token", token)
        } catch (_: Exception) {
            m3u8
        }
    }

    private fun appendQueryParameter(url: String, key: String, value: String): String {
        val uri = URI(url)
        val encodedPair = "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        val newQuery = if (uri.rawQuery.isNullOrEmpty()) encodedPair else "${uri.rawQuery}&$encodedPair"
        return URI(uri.scheme, uri.rawAuthority, uri.rawPath, newQuery, uri.rawFragment).toASCIIString()
    }

    private fun exchange(input: String, key1: String, key2: String): String =
        buildString(input.length) {
            for (ch in input) {
                val idx = key1.indexOf(ch)
                append(if (idx != -1) key2[idx] else ch)
            }
        }

    internal fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }
        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (k in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
            val rnd = s[(s[i] + s[j]) and 0xFF]
            out[k] = (data[k].toInt() xor rnd).toByte()
        }
        return out
    }

    private const val URL_SAFE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    internal fun base64UrlEncode(bytes: ByteArray, pad: Boolean): String {
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(URL_SAFE_ALPHABET[(triple ushr 18) and 0x3F])
            out.append(URL_SAFE_ALPHABET[(triple ushr 12) and 0x3F])
            if (hasB1) out.append(URL_SAFE_ALPHABET[(triple ushr 6) and 0x3F]) else if (pad) out.append('=')
            if (hasB2) out.append(URL_SAFE_ALPHABET[triple and 0x3F]) else if (pad) out.append('=')
            i += 3
        }
        return out.toString()
    }

    internal fun base64Decode(input: String): ByteArray {
        val cleaned = input.replace('-', '+').replace('_', '/').filter { !it.isWhitespace() }
        val out = ArrayList<Byte>((cleaned.length * 3) / 4)
        var buffer = 0
        var bits = 0
        for (ch in cleaned) {
            if (ch == '=') break
            val val6 = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+' -> 62
                '/' -> 63
                else -> continue
            }
            buffer = (buffer shl 6) or val6
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer ushr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}
