package com.adamsbuilds.valflix

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import com.adamsbuilds.valflix.ui.App
import com.adamsbuilds.valflix.ui.ValFlixTheme

class MainActivity : ComponentActivity() {
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN) when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT ->
                com.adamsbuilds.valflix.ui.SmoothScroll.repeating = event.repeatCount > 0
        } else if (event.action == android.view.KeyEvent.ACTION_UP) com.adamsbuilds.valflix.ui.SmoothScroll.repeating = false
        return super.dispatchKeyEvent(event)
    }

    override fun onStop() {
        super.onStop()
        // Snapshot of this session's system log, kept for the next log report.
        Thread { com.adamsbuilds.valflix.core.AppLog.saveSystemLog() }.start()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (com.adamsbuilds.valflix.ui.ExitPrompt.exiting && isFinishing) {
            // Exit chosen: settings were saved as the screen stopped. Keep this session's system log, give
            // file saves already under way a moment to finish, then end the process.
            com.adamsbuilds.valflix.core.AppLog.saveSystemLog()
            android.os.Handler(mainLooper).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 400)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        com.adamsbuilds.valflix.tv.Launch.handle(intent)
    }

    // Searching from the in-app search key opens ValFlix's own Search tab.
    override fun onSearchRequested(): Boolean {
        com.adamsbuilds.valflix.tv.Launch.request = com.adamsbuilds.valflix.tv.LaunchRequest.Search(null, voice = true)
        return true
    }

    override fun onKeyLongPress(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            com.adamsbuilds.valflix.ui.ExitPrompt.visible = true
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        // The remote's search / mic key: open Search and listen.
        if (keyCode == android.view.KeyEvent.KEYCODE_SEARCH) {
            com.adamsbuilds.valflix.tv.Launch.request = com.adamsbuilds.valflix.tv.LaunchRequest.Search(null, voice = true)
            return true
        }
        // Track Back so holding it is reported as a long press (and the release isn't a normal Back).
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK) event.startTracking()
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        com.adamsbuilds.valflix.tv.Launch.handle(intent)
        graph.updater.noteStart(intent)
        com.adamsbuilds.valflix.tv.WatchNext.sync(this, graph.prefs)
        setContent {
            ValFlixTheme { App() }
        }
    }
}
