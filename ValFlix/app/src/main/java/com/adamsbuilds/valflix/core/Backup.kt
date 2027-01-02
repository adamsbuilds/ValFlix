package com.adamsbuilds.valflix.core

import android.content.Context
import android.os.Build
import android.os.Environment
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A backup file of everything set up in ValFlix, kept on the device in Download/ValFlix (Settings › About).
 * It holds your sign-ins and keys, in a folder other apps can read, so it's locked with a password you choose:
 * without it nobody can open the file, ValFlix included.
 */
object Backup {
    const val EXTENSION = "valflix"
    const val SHORTEST = 4
    private val MAGIC = "VALFLIXBACKUP1\n".toByteArray(Charsets.US_ASCII)
    private const val ROUNDS = 300_000

    /** Android 8 and up have the stronger one; older ones only this. Which one a file used is written in it. */
    private val ways = listOf("PBKDF2WithHmacSHA256", "PBKDF2WithHmacSHA1")

    private fun key(way: Int, password: String, salt: ByteArray, rounds: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, rounds, 256)
        return SecretKeySpec(SecretKeyFactory.getInstance(ways[way]).generateSecret(spec).encoded, "AES")
    }

    /** [content] locked with [password]: the heading, how the key is made (1 + 4 bytes), 16 of salt, 12 of iv, then the rest. */
    fun lock(content: JSONObject, password: String): ByteArray {
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val way = ways.indexOfFirst { w -> runCatching { SecretKeyFactory.getInstance(w) }.isSuccess }
        val head = MAGIC + byteArrayOf(way.toByte()) + java.nio.ByteBuffer.allocate(4).putInt(ROUNDS).array() + salt + iv
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(way, password, salt, ROUNDS), GCMParameterSpec(128, iv))
        cipher.updateAAD(head)
        val plain = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(content.toString().toByteArray()) } }
        return head + cipher.doFinal(plain.toByteArray())
    }

    sealed interface Opened {
        data class Ok(val content: JSONObject) : Opened
        data object WrongPassword : Opened
        data class NotOne(val why: String) : Opened
    }

    fun isOne(file: ByteArray): Boolean = file.size > MAGIC.size + 49 && file.copyOf(MAGIC.size).contentEquals(MAGIC)

    fun open(file: ByteArray, password: String): Opened {
        if (!isOne(file)) return Opened.NotOne("That isn't a ValFlix backup, or it's damaged.")
        val b = java.nio.ByteBuffer.wrap(file, MAGIC.size, file.size - MAGIC.size)
        val way = b.get().toInt()
        val rounds = b.int
        if (way !in ways.indices || rounds !in 1..5_000_000) return Opened.NotOne("This backup is from a newer ValFlix. Update this one first.")
        val salt = ByteArray(16).also { b.get(it) }
        val iv = ByteArray(12).also { b.get(it) }
        val head = file.copyOf(MAGIC.size + 33)
        val made = runCatching { key(way, password, salt, rounds) }.getOrElse { return Opened.NotOne("This device's Android is too old to open this backup.") }
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, made, GCMParameterSpec(128, iv))
            cipher.updateAAD(head)
            cipher.doFinal(file, head.size, file.size - head.size)
        } catch (e: java.security.GeneralSecurityException) { return Opened.WrongPassword }
        return runCatching { Opened.Ok(JSONObject(java.util.zip.GZIPInputStream(plain.inputStream()).use { it.readBytes() }.decodeToString())) }
            .getOrElse { Opened.NotOne("That backup couldn't be read.") }
    }

    // ---------------------------------------------------------------- Files

    @Suppress("DEPRECATION")
    val folder: File get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ValFlix")
    const val WHERE = "Download/ValFlix"

    /** Up to Android 10 the folder needs permission; from 11 on, ValFlix's own files there don't. */
    val needsPermission: Boolean get() = Build.VERSION.SDK_INT <= 29

    /** From Android 11, files from before ValFlix was reinstalled aren't its own any more: "All files access" shows them. */
    fun seesAll(): Boolean = Build.VERSION.SDK_INT <= 29 || Environment.isExternalStorageManager()

    fun write(bytes: ByteArray): File {
        val dir = folder.apply { mkdirs() }
        val name = "ValFlix backup " + java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date())
        // Written in full before it gets its name: a copy cut short never looks like a good one.
        val part = File(dir, "$name.part")
        try {
            part.writeBytes(bytes)
            val done = File(dir, "$name.$EXTENSION")
            if (!part.renameTo(done)) throw java.io.IOException("couldn't name the file")
            return done
        } finally { part.delete() }
    }

    /** The backups in the folder, newest first. */
    fun files(): List<File> = folder.listFiles { f -> f.isFile && f.extension == EXTENSION }?.sortedByDescending { it.lastModified() }.orEmpty()

    /** This device, the same after ValFlix is reinstalled (not after a factory reset). Not the id itself. */
    @android.annotation.SuppressLint("HardwareIds")
    fun device(context: Context): String {
        val id = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID).orEmpty()
        if (id.isBlank()) return ""
        return java.security.MessageDigest.getInstance("SHA-256").digest("valflix:$id".toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }
}
