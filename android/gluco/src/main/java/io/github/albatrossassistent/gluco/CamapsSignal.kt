package io.github.albatrossassistent.gluco

import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A tiny message between two phones that share the same PC link: the patient's phone says whether CamAPS is open there
 * ("open", "entering" while a meal or bolus is typed, "closed"), and the spare phone reads it to look more often.
 * It goes through the same kind of sealed mailbox on the Albatross server as the glucose reading (server.js /box):
 * AES-GCM with a key made from the PC's secret link, so the server can't read it. Only a state word and a time.
 */
internal object CamapsSignal {
    data class Signal(val state: String, val at: Long)

    private fun sha(t: String) = MessageDigest.getInstance("SHA-256").digest(t.toByteArray())
    private fun target(hook: String): Triple<String, String, String>? {
        val m = Regex("^(https://[^/]+)/hook/(.+?)/*$").find(hook) ?: return null
        val s = m.groupValues[2]
        return Triple(m.groupValues[1], sha("albatross-gluco-signal-id:$s").joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(40), s)
    }
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    fun send(hook: String, state: String, at: Long) {
        val (origin, id, s) = target(hook) ?: return
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sha("albatross-gluco-signal-key:$s"), "AES"), GCMParameterSpec(128, iv))
        val ct = ci.doFinal(JSONObject().put("state", state).put("at", at).toString().toByteArray())
        val conn = URL("$origin/box/$id").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"; conn.doOutput = true; conn.connectTimeout = 8000; conn.readTimeout = 8000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(JSONObject().put("data", b64(iv) + "." + b64(ct)).toString().toByteArray()) }
            conn.responseCode
        } finally { conn.disconnect() }
    }

    /** The sealed text as stored (it changes with every message, even a repeat), and what it says; null if nothing is there. */
    fun fetch(hook: String): Pair<String, Signal>? {
        val (origin, id, s) = target(hook) ?: return null
        val conn = URL("$origin/box/$id").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000; conn.readTimeout = 8000
            if (conn.responseCode != 200) return null
            val data = JSONObject(conn.inputStream.bufferedReader().readText()).getString("data")
            val (iv, ct) = data.split(".").map { Base64.decode(it, Base64.DEFAULT) }
            val ci = Cipher.getInstance("AES/GCM/NoPadding")
            ci.init(Cipher.DECRYPT_MODE, SecretKeySpec(sha("albatross-gluco-signal-key:$s"), "AES"), GCMParameterSpec(128, iv))
            val j = JSONObject(String(ci.doFinal(ct)))
            return data to Signal(j.getString("state"), j.getLong("at"))
        } catch (_: Exception) { return null } finally { conn.disconnect() }
    }
}
