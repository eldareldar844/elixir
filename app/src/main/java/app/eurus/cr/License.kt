package app.eurus.cr

import android.content.Context
import android.provider.Settings
import android.util.Base64
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Офлайн-активация. Приложение показывает ID телефона, владелец подписывает его своим приватным ключом
 * (scripts/issue_code.py), приложение проверяет подпись открытым ключом из assets/pubkey.txt.
 * Код подходит только к одному телефону, после ввода интернет и сервер не нужны.
 */
object License {
    private fun rawId(ctx: Context): String {
        val aid = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        val h = MessageDigest.getInstance("SHA-256").digest(("eurus-cr|$aid").toByteArray())
        return h.take(6).joinToString("") { "%02X".format(it) }
    }

    /** ID для показа пользователю: XXXX-XXXX-XXXX */
    fun prettyId(ctx: Context): String = rawId(ctx).chunked(4).joinToString("-")

    private fun verify(ctx: Context, code: String): Boolean = try {
        val pub = ctx.assets.open("pubkey.txt").bufferedReader().readText().trim()
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(pub, Base64.DEFAULT)))
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initVerify(key)
        sig.update(rawId(ctx).toByteArray())
        sig.verify(Base64.decode(code.filterNot { it.isWhitespace() }, Base64.URL_SAFE))
    } catch (e: Exception) {
        false // неверный код, мусор или нет открытого ключа: просто «не активировано»
    }

    /** true и запоминает код, если он подходит этому телефону; иначе ничего не меняет. */
    fun activate(ctx: Context, code: String): Boolean {
        if (!verify(ctx, code)) return false
        ctx.getSharedPreferences("eurus", Context.MODE_PRIVATE).edit().putString("lic", code.filterNot { it.isWhitespace() }).apply()
        return true
    }

    fun isActivated(ctx: Context): Boolean {
        val c = ctx.getSharedPreferences("eurus", Context.MODE_PRIVATE).getString("lic", null) ?: return false
        return verify(ctx, c)
    }
}
