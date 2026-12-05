package dev.opencode.videolink.controller

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 控制端配对：与被控端相同的 8 位配对码 + HMAC-SHA256 签名。
 * 配对码只保存在本机，控制包不直接发送明文令牌。
 */
object Pairing {
    private const val PREFS = "videolink_ctl"
    private const val KEY_TOKEN = "token"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun token(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TOKEN, "") ?: ""

    fun save(context: Context, token: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TOKEN, normalize(token)).apply()
    }

    fun normalize(raw: String): String =
        raw.uppercase().filter { it.isLetterOrDigit() }

    fun display(token: String): String =
        token.chunked(4).joinToString("-")

    fun sign(token: String, payload: String): String {
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            mac.doFinal(payload.toByteArray(Charsets.UTF_8)).joinToString("") { b ->
                "%02x".format(b)
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun verify(token: String, payload: String, signature: String): Boolean {
        if (token.isEmpty() || signature.isEmpty()) return false
        val expected = sign(token, payload)
        return expected.isNotEmpty() && MessageDigest.isEqual(
            expected.toByteArray(Charsets.US_ASCII),
            signature.lowercase().toByteArray(Charsets.US_ASCII)
        )
    }

    fun generate(): String {
        val rnd = SecureRandom()
        return buildString(8) {
            repeat(8) { append(ALPHABET[rnd.nextInt(ALPHABET.length)]) }
        }
    }
}
