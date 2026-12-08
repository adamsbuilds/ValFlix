package com.adamsbuilds.valflix.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.graph
import java.io.File

/**
 * Android's answers about an update ValFlix is installing through an install session (Android 12+):
 * it may need the user's OK (shown here), it worked (ValFlix restarts as the new version), or it
 * failed, in which case the installer screen is tried on the same file.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { runCatching { context.startActivity(it) } }
            }
            PackageInstaller.STATUS_SUCCESS -> AppLog.i("update", "update installed")
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                AppLog.i("update", "update cancelled")
                Toast.makeText(context, "Update cancelled", Toast.LENGTH_SHORT).show()
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                AppLog.w("update", "install session failed (status $status): $msg. Trying the installer screen")
                context.graph.prefs.set(Updater.REOPEN_KEY, false)
                val path = context.graph.prefs.str("update.apk")
                if (path.isNotBlank() && File(path).exists()) runCatching { context.graph.updater.installWithInstaller(context, File(path)) }
            }
        }
    }
}

/**
 * After ValFlix updates itself through an install session (Android 12+) it's closed by Android:
 * open it again as the new version. Many devices (most TVs) don't allow that; the next start notes
 * whether it worked (Updater.noteStart). Updates through the installer screen end with its Open button.
 */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.graph.prefs
        if (!prefs.bool(Updater.REOPEN_KEY, false)) return
        prefs.set(Updater.REOPEN_KEY, false)
        AppLog.i("update", "updated: reopening")
        runCatching {
            context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?.putExtra(Updater.EXTRA_REOPENED, true)
                ?.let { context.startActivity(it) }
        }
    }
}
