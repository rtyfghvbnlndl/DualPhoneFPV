package dev.opencode.videolink

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 控制通道配对：
 *  - 被控端首次启动生成 8 位配对码（约 40 bit），持久化；
 *  - 控制端保存同一个配对码，所有控制包用 HMAC-SHA256 签名；
 *  - 被控端校验签名，未配对/签名错误的包不执行。
 */
object Pairing {
    private const val PREFS = "videolink_secure"
    private const val KEY_TOKEN = "ctrl_token"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun token(context: Context): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = p.getString(KEY_TOKEN, "") ?: ""
        if (old.length >= 8) return old
        val fresh = generate()
        p.edit().putString(KEY_TOKEN, fresh).apply()
        return fresh
    }

    fun reset(context: Context): String {
        val fresh = generate()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TOKEN, fresh).apply()
        return fresh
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

    private fun generate(): String {
        val rnd = SecureRandom()
        return buildString(8) {
            repeat(8) { append(ALPHABET[rnd.nextInt(ALPHABET.length)]) }
        }
    }
}
