package com.adamsbuilds.valflix.core

import kotlinx.coroutines.delay
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * ValFlix's relay (a small Cloudflare Worker) for "Paste from phone" and "Send settings to another
 * device". Everything is encrypted on the device before it's sent: paste keys only ever travel in
 * the QR code, and settings are encrypted to the receiving device's own key. The relay holds a
 * session for 10 minutes and deletes it once it's collected.
 */
object Relay {
    const val BASE = "https://valflix-relay.logs-valflix.workers.dev"
    private val random = SecureRandom()

    fun b64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)

    fun unb64(text: String): ByteArray = android.util.Base64.decode(text, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)

    private fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    class Session(val id: String, val rt: String, val code: String?, val expiresAt: Long)

    sealed interface Wait {
        data class Got(val payload: String) : Wait
        data object Expired : Wait
        data class Failed(val message: String) : Wait
    }

    /**
     * Why the relay couldn't be reached, in words a user can act on. A code of -1 means the request never
     * got an answer at all (the body then holds the connection's own error), which is nearly always
     * something on the user's network: a DNS blocker (Pi-hole, AdGuard, NextDNS) or a VPN/firewall
     * blocking workers.dev, no internet, or a wrong clock breaking the secure connection.
     */
    fun unreachable(r: HttpResult): String {
        val why = r.body.lowercase()
        val msg = when {
            r.code != -1 -> "ValFlix's relay answered with an error (${r.code}). Try again in a minute."
            "unable to resolve host" in why || "no address associated" in why ->
                "Couldn't look up ValFlix's relay. A DNS or ad blocker (like Pi-hole, AdGuard or NextDNS) may be blocking workers.dev: allow valflix-relay.logs-valflix.workers.dev and try again."
            "certificate" in why || "ssl" in why || "handshake" in why || "trust anchor" in why ->
                "Couldn't make a secure connection to ValFlix's relay. Check this device's date and time are right, or turn off any VPN or filter app."
            "timeout" in why || "timed out" in why ->
                "ValFlix's relay didn't answer in time. Check this device's internet connection, or turn off any VPN or filter app."
            "failed to connect" in why || "refused" in why || "unreachable" in why || "reset" in why ->
                "Something on this network is blocking ValFlix's relay. Turn off any VPN or firewall app, or allow valflix-relay.logs-valflix.workers.dev."
            else -> "Couldn't reach ValFlix's relay. Check this device's internet connection, or turn off any VPN or ad blocker."
        }
        AppLog.w("relay", "couldn't reach the relay (${r.code}): ${r.body.take(160)}")
        return msg
    }

    private suspend fun start(kind: String, pub: String? = null): Result<Session> {
        val body = JSONObject().put("kind", kind).apply { if (pub != null) put("pub", pub) }
        val r = Http.postJson("$BASE/v1/session", body.toString(), timeoutSec = 15)
        val o = r.obj()
        if (!r.ok || o == null) return Result.failure(Exception(o?.str("error") ?: unreachable(r)))
        return Result.success(Session(o.getString("id"), o.getString("rt"), o.str("code"), o.optLong("expires")))
    }

    /** Waits (in turns of up to 25 seconds on the relay) until something arrives or the session ends. */
    suspend fun waitFor(s: Session): Wait {
        var failures = 0
        // Bounded by this device's own uptime clock as well as the relay's expiry time, so a device whose
        // date is wrong can't keep asking past the session, and by a fixed number of asks whatever happens.
        val started = android.os.SystemClock.elapsedRealtime()
        val ttl = (s.expiresAt - System.currentTimeMillis()).coerceIn(0L, 11 * 60_000L)
        var asks = 0
        while (System.currentTimeMillis() < s.expiresAt && android.os.SystemClock.elapsedRealtime() - started < ttl && asks < 60) {
            asks++
            val sentAt = android.os.SystemClock.elapsedRealtime()
            val r = Http.get("$BASE/v1/session/${s.id}/wait?rt=${s.rt}", timeoutSec = 40)
            when {
                r.code == 200 -> return r.obj()?.str("payload")?.let { Wait.Got(it) } ?: Wait.Failed("The relay sent something unreadable.")
                r.code == 204 -> {
                    failures = 0
                    // The relay normally holds each ask about 25 seconds. If "nothing yet" ever comes back
                    // quickly, pause before asking again rather than asking as fast as the network allows.
                    if (android.os.SystemClock.elapsedRealtime() - sentAt < 5_000) delay(10_000)
                }
                r.code == 404 -> return Wait.Expired
                else -> {
                    failures++
                    if (failures >= 5) return Wait.Failed(unreachable(r))
                    delay(3_000)
                }
            }
        }
        return Wait.Expired
    }

    private suspend fun send(id: String, payload: String): String? {
        val r = Http.postJson("$BASE/v1/session/$id", JSONObject().put("payload", payload).toString(), method = "PUT", timeoutSec = 30)
        return if (r.ok) null else r.obj()?.str("error") ?: if (r.code == -1) unreachable(r) else "Couldn't send (error ${r.code})."
    }

    // ---------------------------------------------------------------- Paste from phone

    class Paste(val session: Session, private val key: ByteArray) {
        /** What the phone opens: the key is after the "#", which browsers never send to the relay. */
        val url: String get() = "$BASE/p/${session.id}#k=${b64(key)}"

        fun open(payload: String): String? = runCatching {
            val all = unb64(payload)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, all, 0, 12))
            val plain = cipher.doFinal(all, 12, all.size - 12)
            JSONObject(String(plain, Charsets.UTF_8)).optString("text").trim()
        }.getOrNull()
    }

    suspend fun startPaste(): Result<Paste> = start("paste").map { Paste(it, randomBytes(32)) }

    // ---------------------------------------------------------------- Settings transfer

    private fun ecKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun hkdf(secret: ByteArray, salt: ByteArray, info: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(secret)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        return mac.doFinal(info.toByteArray() + byteArrayOf(1)).copyOf(32)
    }

    private fun sharedKey(mine: KeyPair, theirs: ByteArray, sessionId: String): ByteArray {
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(theirs))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(mine.private)
        agreement.doPhase(pub, true)
        return hkdf(agreement.generateSecret(), sessionId.toByteArray(), "valflix-transfer-v1")
    }

    /**
     * Three words worked out from both devices' keys. They match on both screens only when the
     * settings really go between these two devices, so a wrong code can't slip settings in.
     */
    fun words(receiverPub: ByteArray, senderPub: ByteArray): String {
        val h = MessageDigest.getInstance("SHA-256").digest(receiverPub + senderPub)
        return (0 until 3).joinToString("  ·  ") { WORDS[(h[it].toInt() and 0xff) % WORDS.size] }
    }

    /** The new device: waits for settings, which only it can open. */
    class Receiver(val session: Session, private val keys: KeyPair = ecKeyPair()) {
        val code: String get() = session.code.orEmpty()
        val publicKey: ByteArray get() = keys.public.encoded

        /** The settings and the matching words, or null when they can't be opened. */
        fun open(payload: String): Pair<JSONObject, String>? = runCatching {
            val o = JSONObject(String(unb64(payload), Charsets.UTF_8))
            val senderPub = unb64(o.getString("epk"))
            val key = sharedKey(keys, senderPub, session.id)
            val iv = unb64(o.getString("iv"))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            val plain = cipher.doFinal(unb64(o.getString("ct")))
            JSONObject(String(plain, Charsets.UTF_8)) to words(keys.public.encoded, senderPub)
        }.getOrNull()
    }

    suspend fun startReceiving(): Result<Receiver> {
        val keys = ecKeyPair()
        return start("transfer", b64(keys.public.encoded)).map { Receiver(it, keys) }
    }

    /** The old device, once it has the new one's code: shows the words, then sends. */
    class Sender(private val id: String, private val receiverPub: ByteArray) {
        private val keys = ecKeyPair()
        val words: String get() = words(receiverPub, keys.public.encoded)

        /** The settings, encrypted so only the receiving device can open them. */
        fun seal(settings: JSONObject): String {
            val key = sharedKey(keys, receiverPub, id)
            val iv = randomBytes(12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(settings.toString().toByteArray(Charsets.UTF_8))
            val box = JSONObject().put("epk", b64(keys.public.encoded)).put("iv", b64(iv)).put("ct", b64(ct))
            return b64(box.toString().toByteArray(Charsets.UTF_8))
        }

        suspend fun send(settings: JSONObject): String? = Relay.send(id, seal(settings))
    }

    suspend fun findReceiver(code: String): Result<Sender> {
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) return Result.failure(Exception("Enter the 6-digit code shown on the other device."))
        val r = Http.get("$BASE/v1/code/$digits", timeoutSec = 15)
        val o = r.obj()
        if (!r.ok || o == null) return Result.failure(Exception(o?.str("error") ?: unreachable(r)))
        return runCatching { Sender(o.getString("id"), unb64(o.getString("pub"))) }
    }

    private val WORDS = listOf(
        "apple", "anchor", "arrow", "badge", "bamboo", "banjo", "basket", "beacon", "berry", "bison", "blanket", "bloom",
        "bolt", "bottle", "breeze", "brick", "bridge", "bucket", "butter", "cabin", "cactus", "camera", "candle", "canoe",
        "canyon", "carpet", "castle", "cedar", "cherry", "circle", "clover", "cobalt", "comet", "copper", "coral", "cotton",
        "crane", "crayon", "cricket", "crystal", "dahlia", "daisy", "delta", "desert", "diamond", "dolphin", "dragon", "drum",
        "eagle", "echo", "ember", "falcon", "feather", "fern", "fiddle", "firefly", "flame", "flute", "forest", "fossil",
        "garden", "garnet", "glacier", "globe", "granite", "grape", "gravel", "guitar", "hammer", "harbor", "hazel", "helmet",
        "honey", "horizon", "igloo", "island", "ivory", "jacket", "jasmine", "jelly", "jewel", "jungle", "kettle", "kite",
        "koala", "ladder", "lagoon", "lantern", "lemon", "lily", "lion", "lotus", "magnet", "mango", "maple", "marble",
        "meadow", "melon", "meteor", "mint", "mirror", "monkey", "moose", "mosaic", "mountain", "muffin", "nectar", "needle",
        "nickel", "noodle", "oasis", "ocean", "olive", "onion", "orange", "orbit", "orchid", "otter", "paddle", "palace",
        "panda", "panther", "paper", "parrot", "peach", "pebble", "pencil", "pepper", "piano", "pillow", "pine", "planet",
        "plum", "pocket", "poppy", "prairie", "prism", "pumpkin", "puzzle", "quartz", "quill", "rabbit", "radar", "rainbow",
        "raven", "reef", "ribbon", "river", "robin", "rocket", "saddle", "salmon", "sapphire", "satin", "saturn", "shadow",
        "shell", "silver", "sketch", "sky", "sloth", "snow", "socket", "spark", "sphinx", "spider", "spiral", "spruce",
        "squash", "stable", "star", "stone", "storm", "sugar", "summit", "sunset", "swan", "tablet", "tango", "teapot",
        "temple", "thistle", "thunder", "tiger", "timber", "toffee", "tomato", "topaz", "torch", "tower", "tractor", "tulip",
        "tundra", "turtle", "umbrella", "valley", "velvet", "violet", "volcano", "wagon", "walnut", "walrus", "willow", "window",
        "winter", "wizard", "yarn", "zebra", "zephyr", "zinc",
    )
}
