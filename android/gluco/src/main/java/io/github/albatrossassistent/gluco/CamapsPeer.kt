package io.github.albatrossassistent.gluco

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Phone to phone, nothing in between: the spare (companion) phone listens on the home network, the patient's phone tells it
 * whether CamAPS is open there ("open", "entering" while a meal or bolus is typed, "closed").
 *
 * Pairing: the spare phone shows a QR code (its address, port and a pairing id) and, separately, a 16-digit code. The patient's
 * phone scans the QR code and is given the 16 digits by hand. The code is never in the QR code and never sent: it only makes the
 * key (AES-GCM) that seals every message, so someone who sees the QR code, or the network, can neither send nor read anything.
 * A message also carries its time and must be newer than the last one, so a recording of one is no use.
 */
internal object CamapsPeer {
    const val PORT = 48620
    private const val PREFS = "camaps_peer"
    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun sha(t: String) = MessageDigest.getInstance("SHA-256").digest(t.toByteArray())
    private fun key(code: String, id: String) = SecretKeySpec(sha("gluco-peer-v1:$code:$id"), "AES")
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun random(n: Int, digits: Boolean): String {
        val r = SecureRandom()
        return if (digits) (1..n).joinToString("") { r.nextInt(10).toString() } else (1..n).joinToString("") { "%x".format(r.nextInt(16)) }
    }

    // ---- the spare phone ----
    fun code(c: Context): String = p(c).getString("code", null) ?: random(16, true).also { p(c).edit().putString("code", it).apply() }
    fun id(c: Context): String = p(c).getString("id", null) ?: random(8, false).also { p(c).edit().putString("id", it).apply() }
    fun renew(c: Context) = p(c).edit().remove("code").remove("id").apply()
    fun ip(c: Context): String? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val props = cm.getLinkProperties(cm.activeNetwork ?: return null) ?: return null
        return props.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }
    /** What the QR code holds: address, port and pairing id. Not the 16 digits. */
    fun qr(c: Context): String? = ip(c)?.let { "gluco-peer:1:$it:$PORT:${id(c)}" }
    fun spaced(code: String) = code.chunked(4).joinToString(" ")

    class Server(private val c: Context, private val onSignal: (String) -> String?) {
        @Volatile private var running = false
        private var socket: ServerSocket? = null
        private var newest = 0L
        fun start() {
            if (running) return
            running = true
            Thread {
                try {
                    val s = ServerSocket(PORT); socket = s
                    while (running) {
                        val client = try { s.accept() } catch (_: Exception) { break }
                        try { handle(client) } catch (_: Exception) {} finally { try { client.close() } catch (_: Exception) {} }
                    }
                } catch (_: Exception) {}
                running = false
            }.start()
        }
        fun stop() { running = false; try { socket?.close() } catch (_: Exception) {}; socket = null }

        private fun handle(client: Socket) {
            client.soTimeout = 3000
            val line = client.getInputStream().bufferedReader().let { r ->
                val sb = StringBuilder()
                while (sb.length < 2048) { val ch = r.read(); if (ch < 0 || ch == '\n'.code) break; sb.append(ch.toChar()) }
                sb.toString()
            }
            val (iv, ct) = line.trim().split(".").takeIf { it.size == 2 }?.map { Base64.decode(it, Base64.DEFAULT) } ?: return
            val ci = Cipher.getInstance("AES/GCM/NoPadding")
            ci.init(Cipher.DECRYPT_MODE, key(code(c), id(c)), GCMParameterSpec(128, iv))
            val j = JSONObject(String(ci.doFinal(ct)))
            val at = j.getLong("t"); val state = j.getString("s")
            if (Math.abs(System.currentTimeMillis() - at) > 120_000L || at <= newest || state !in setOf("open", "entering", "closed", "hello", "wake")) return
            newest = at
            p(c).edit().putLong("heardAt", System.currentTimeMillis()).apply()
            // "wake" is answered with what the spare phone could do: "ok opened" or "ok locked"
            val reply = onSignal(state)?.let { "ok $it" } ?: "ok"
            client.getOutputStream().apply { write("$reply\n".toByteArray()); flush() }
        }
    }

    // ---- the patient's phone ----
    private fun spare(c: Context): List<String>? = p(c).getString("spare", null)?.split("|")?.takeIf { it.size == 4 }
    fun paired(c: Context) = spare(c) != null
    /** The QR code was scanned: remember the address until the 16 digits are entered. */
    fun scanned(c: Context, raw: String): Boolean {
        val m = Regex("^gluco-peer:1:((?:\\d{1,3}\\.){3}\\d{1,3}):(\\d{1,5}):([0-9a-f]{8})$").matchEntire(raw.trim()) ?: return false
        p(c).edit().putString("pending", m.groupValues[1] + "|" + m.groupValues[2] + "|" + m.groupValues[3]).apply()
        return true
    }
    fun pending(c: Context) = p(c).getString("pending", null) != null
    /** The 16 digits were typed in: pair, and prove it by sending one message. Returns an error text or null. */
    fun finish(c: Context, digits: String): String? {
        val code = digits.filter { it.isDigit() }
        if (code.length != 16) return "The code has 16 digits"
        val pend = p(c).getString("pending", null)?.split("|") ?: return "Scan the QR code on the spare phone first"
        val old = p(c).getString("spare", null)
        p(c).edit().putString("spare", pend.joinToString("|") + "|" + code).apply()
        val err = try { sendNow(c, "hello"); null } catch (e: Exception) { e.message ?: "No answer" }
        if (err != null) { if (old == null) p(c).edit().remove("spare").apply() else p(c).edit().putString("spare", old).apply(); return "The spare phone didn't accept it: $err" }
        p(c).edit().remove("pending").apply()
        return null
    }
    fun forget(c: Context) = p(c).edit().remove("spare").remove("pending").apply()

    /** Throws when the spare phone can't be reached or didn't accept the message (wrong code or a clock that is far off). */
    fun sendNow(c: Context, state: String): String {
        val (ip, port, id, code) = spare(c) ?: throw IllegalStateException("not paired")
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(Cipher.ENCRYPT_MODE, key(code, id), GCMParameterSpec(128, iv))
        val ct = ci.doFinal(JSONObject().put("s", state).put("t", System.currentTimeMillis()).toString().toByteArray())
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, port.toInt()), 2000); s.soTimeout = 3000
            s.getOutputStream().apply { write((b64(iv) + "." + b64(ct) + "\n").toByteArray()); flush() }
            val answer = s.getInputStream().bufferedReader().readLine() ?: ""
            if (answer != "ok" && !answer.startsWith("ok ")) throw IllegalStateException("wrong code")
            p(c).edit().putLong("sentAt", System.currentTimeMillis()).putString("error", "").apply()
            return answer.removePrefix("ok").trim()
        }
    }
    fun failed(c: Context, e: Exception) = p(c).edit().putString("error", e.message ?: e.javaClass.simpleName).apply()

    fun state(c: Context, companion: Boolean): JSONObject {
        val j = JSONObject().put("paired", paired(c)).put("pending", pending(c)).put("sentAt", p(c).getLong("sentAt", 0))
            .put("error", p(c).getString("error", "")).put("heardAt", p(c).getLong("heardAt", 0))
        if (companion) j.put("qr", qr(c) ?: JSONObject.NULL).put("code", spaced(code(c)))
        return j
    }
}
