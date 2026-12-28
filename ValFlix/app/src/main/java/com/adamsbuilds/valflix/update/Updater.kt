package com.adamsbuilds.valflix.update

import android.content.Context
import com.adamsbuilds.valflix.core.AppLog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/** A published version, as described by version.json next to the public APK. */
data class UpdateInfo(val versionCode: Int, val versionName: String, val apkUrl: String, val notes: String, val beta: Boolean = false)

/**
 * Self-update: compares this build with the published version.json (read from the raw GitHub file), downloads the new APK and
 * hands it to Android's installer. Only builds you choose to publish ever show up here.
 *
 * Two tracks: official (everyone) and beta (Settings › About › Receive Beta Versions). Beta testers
 * get whichever of the two is newer, so an official release reaches them too. Version codes only
 * ever go up across both tracks, so moving between them never needs a downgrade.
 */
class Updater(private val prefs: com.adamsbuilds.valflix.core.Prefs) {
    companion object {
        /** Raw GitHub files, which are live as soon as they're pushed (the github.io copy can lag). */
        private const val RAW = "https://raw.githubusercontent.com/adamsbuilds/repo/master/"
        const val VERSION_URL = RAW + "valflix/version.json"
        const val APK_URL = RAW + "valflix/ValFlix.apk"
        const val BETA_VERSION_URL = RAW + "valflix/beta/version.json"

        /** This build was published as a beta. */
        val isBetaBuild: Boolean get() = BuildConfig.CHANNEL == "beta"

        /** "0.1.66 (beta)" etc., for Settings › About. */
        val versionLabel: String get() = BuildConfig.VERSION_NAME + if (isBetaBuild) " (beta)" else ""

        /** Always download from the raw file, even if version.json names the github.io copy. */
        private fun rawApk(url: String?): String = when {
            url.isNullOrBlank() -> APK_URL
            url.startsWith("https://adamsbuilds.github.io/repo/") -> RAW + url.removePrefix("https://adamsbuilds.github.io/repo/")
            else -> url
        }
        private const val AUTHORITY_SUFFIX = ".updates"
        /** Set when an install session is used: ValFlix reopens itself once the update is in. */
        const val REOPEN_KEY = "update.reopen"
        /** Whether ValFlix reopening itself after an update works on this device: 1 yes, 0 no, unset unknown. */
        const val REOPEN_WORKS_KEY = "update.reopen_works"
        /** Set while an update's reopen is pending: the next start tells whether it worked. */
        const val REOPEN_PENDING_KEY = "update.reopen_pending"
        /** Extra on the intent ValFlix reopens itself with after an update. */
        const val EXTRA_REOPENED = "com.adamsbuilds.valflix.REOPENED_AFTER_UPDATE"
    }

    /** The update waiting to be offered (null = none / already up to date). */
    var available by mutableStateOf<UpdateInfo?>(null)
    /** Download progress 0..1 while an update is downloading, null otherwise. */
    var progress by mutableStateOf<Float?>(null)
    private var checkedThisRun = false
    private var lastCheck = 0L

    /** Checks again if the last look was more than 15 minutes ago. */
    suspend fun checkIfStale(): UpdateInfo? =
        if (System.currentTimeMillis() - lastCheck > 15 * 60_000) check(force = true) else available

    /** Settings › About › Receive Beta Versions. */
    var betaEnabled: Boolean
        get() = prefs.bool("update.beta", false)
        set(v) = prefs.set("update.beta", v)

    private suspend fun read(url: String, beta: Boolean): UpdateInfo? {
        val o = Http.get("$url?t=${System.currentTimeMillis() / 60_000}", timeoutSec = 15).obj() ?: return null
        val code = o.optInt("versionCode", 0)
        if (code <= 0) return null
        return UpdateInfo(code, o.optString("versionName", code.toString()), rawApk(o.str("apkUrl")), o.optString("notes", ""), beta)
    }

    /** The newest official version, whatever this device is on. */
    suspend fun latestOfficial(): UpdateInfo? = read(VERSION_URL, beta = false)

    /** Looks for a newer published version. With [force] it checks again even if it already did. */
    suspend fun check(force: Boolean = false): UpdateInfo? {
        // A side build (the servers test) is another app: ValFlix's updates aren't for it.
        if (BuildConfig.SIDE.isNotBlank()) return null
        if (checkedThisRun && !force) return available
        checkedThisRun = true
        lastCheck = System.currentTimeMillis()
        val official = read(VERSION_URL, beta = false)
        val beta = if (betaEnabled) read(BETA_VERSION_URL, beta = true) else null
        val newest = listOfNotNull(official, beta).maxByOrNull { it.versionCode } ?: return null
        available = if (newest.versionCode > BuildConfig.VERSION_CODE) newest else null
        return available
    }

    /** Android 8+ asks once per app before it may install updates. */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    /** Fire TV (Amazon): its Settings don't let apps open that screen, so you turn it on by hand. */
    fun isFireTv(context: Context): Boolean =
        Build.MANUFACTURER.equals("Amazon", ignoreCase = true) || context.packageManager.hasSystemFeature("amazon.hardware.fire_tv")

    /**
     * Opens the "install unknown apps" switch for ValFlix. Some devices refuse to let an app open it
     * (Fire TV threw a SecurityException and ValFlix closed): then the general settings, then nothing.
     * Returns false when nothing could be opened, so the dialog says where to find it instead.
     */
    fun openInstallPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
        )
        for (i in tries) {
            val ok = runCatching { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { AppLog.w("update", "couldn't open ${i.action}: ${it.javaClass.simpleName}") }
                .isSuccess
            if (ok) return true
        }
        return false
    }

    /** Downloads the APK into the app's cache, reporting [progress]. Returns the file or null. */
    suspend fun download(context: Context, info: UpdateInfo): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "ValFlix-${info.versionCode}.apk")
        progress = 0f
        try {
            Http.client.newCall(Request.Builder().url(info.apkUrl).header("User-Agent", Http.USER_AGENT).build()).execute().use { r ->
                if (!r.isSuccessful) return@withContext null
                val body = r.body ?: return@withContext null
                val total = body.contentLength().takeIf { it > 0 } ?: 20_000_000L
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            progress = (done.toFloat() / total).coerceIn(0f, 1f)
                        }
                    }
                }
            }
            out
        } catch (e: Exception) {
            null
        } finally {
            progress = null
        }
    }

    /**
     * Android 12+: installs the downloaded update through an Android install session, with no prompt
     * once ValFlix installed itself before, and ValFlix reopens by itself afterwards. Android 11 and
     * older (where a session still asks, and reopening after it isn't dependable): Android's installer
     * screen opens on the file, ending with its own Open button. The installer screen is also used if
     * the session can't be started.
     */
    fun install(context: Context, apk: File, info: UpdateInfo? = null) {
        info?.let {
            // Shown once after the update ("Updated to 0.1.x").
            prefs.set("update.whatsnew.code", it.versionCode)
            prefs.set("update.whatsnew.name", it.versionName)
            prefs.set("update.whatsnew.notes", it.notes)
        }
        prefs.set("update.apk", apk.absolutePath)
        prefs.set(REOPEN_KEY, false)
        if (Build.VERSION.SDK_INT >= 31 && installWithSession(context, apk)) return
        com.adamsbuilds.valflix.core.AppLog.i("update", "installing through Android's installer screen")
        installWithInstaller(context, apk)
    }

    /**
     * Whether ValFlix will come back by itself after this update. Android 11 and older use the
     * installer screen (its Open button reopens). Otherwise this device's last update answers; before
     * any, phones and tablets are expected to reopen and TVs not (Android blocks it on most of them).
     */
    fun reopensByItself(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return when (prefs.int(REOPEN_WORKS_KEY, -1)) {
            1 -> true
            0 -> false
            else -> !com.adamsbuilds.valflix.ui.isTelevision(context)
        }
    }

    /**
     * Called as ValFlix starts: if an update's reopen was pending, this start says whether it worked
     * (ValFlix opened itself) or not (it was opened some other way), for the next update to go by.
     */
    fun noteStart(intent: Intent?) {
        if (!prefs.bool(REOPEN_PENDING_KEY, false)) return
        prefs.set(REOPEN_PENDING_KEY, false)
        val reopened = intent?.getBooleanExtra(EXTRA_REOPENED, false) == true
        prefs.set(REOPEN_WORKS_KEY, if (reopened) 1 else 0)
        com.adamsbuilds.valflix.core.AppLog.i("update", if (reopened) "reopened by itself after the update" else "wasn't reopened by itself after the update (opened by hand)")
    }

    private fun installWithSession(context: Context, apk: File): Boolean = runCatching {
        val installer = context.packageManager.packageInstaller
        val params = android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(apk.length())
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        if (Build.VERSION.SDK_INT >= 34) params.setRequestUpdateOwnership(true)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("ValFlix.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0)
            val result = android.app.PendingIntent.getBroadcast(context, id, Intent(context, InstallResultReceiver::class.java), flags)
            session.commit(result.intentSender)
        }
        com.adamsbuilds.valflix.core.AppLog.i("update", "installing through Android's install session (reopens by itself here: ${reopensByItself(context)})")
        prefs.set(REOPEN_KEY, true)
        prefs.set(REOPEN_PENDING_KEY, true)
        true
    }.getOrElse {
        com.adamsbuilds.valflix.core.AppLog.w("update", "install session didn't start (${it.javaClass.simpleName} ${it.message}): using the installer screen")
        false
    }

    /** The old way: Android's installer screen on the downloaded file. */
    fun installWithInstaller(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + AUTHORITY_SUFFIX, apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
