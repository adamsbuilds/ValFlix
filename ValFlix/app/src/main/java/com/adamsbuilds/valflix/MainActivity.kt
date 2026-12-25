package com.adamsbuilds.valflix

import android.os.Bundle
import android.view.MotionEvent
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

    /**
     * A mouse's left button works like a finger: click opens, hold opens the menu, and dragging moves rows
     * sideways and pages up and down (Android's lists only scroll for touch, never for a mouse drag). Only
     * left-button mouse presses are changed; the right button (Back, below), the wheel (lists scroll for it already),
     * the remote, the keyboard and real touch reach the app exactly as before.
     */
    private var mouseAsFinger = false

    /** A right-button press going on: it's Back, and none of it reaches the app (it clicked like the left button). */
    private var mouseBack = false

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        val mouse = ev.pointerCount == 1 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
        if (ev.actionMasked == MotionEvent.ACTION_DOWN)
            mouseBack = mouse && (ev.buttonState and MotionEvent.BUTTON_SECONDARY) != 0 && (ev.buttonState and MotionEvent.BUTTON_PRIMARY) == 0
        if (mouseBack) {
            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                mouseBack = false
                // The same as the remote's Back key, so every screen handles it the way it handles that.
                val now = android.os.SystemClock.uptimeMillis()
                dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK, 0))
                dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK, 0))
            }
            else if (ev.actionMasked == MotionEvent.ACTION_CANCEL) mouseBack = false
            return true
        }
        val touch = mouseAsTouch(ev) ?: return super.dispatchTouchEvent(ev)
        return try { super.dispatchTouchEvent(touch) } finally { touch.recycle() }
    }

    // The button press/release that come alongside a left click would reach the app as a second, mouse
    // pointer: swallowed while the click is going in as a finger.
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val a = ev.actionMasked
        if ((a == MotionEvent.ACTION_BUTTON_PRESS || a == MotionEvent.ACTION_BUTTON_RELEASE) && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            if (ev.actionButton == MotionEvent.BUTTON_PRIMARY && (mouseAsFinger || a == MotionEvent.ACTION_BUTTON_RELEASE)) return true
            if (ev.actionButton == MotionEvent.BUTTON_SECONDARY) return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun mouseAsTouch(ev: android.view.MotionEvent): android.view.MotionEvent? {
        val mouse = ev.pointerCount == 1 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> mouseAsFinger = mouse && (ev.buttonState and MotionEvent.BUTTON_PRIMARY) != 0
            else -> if (!mouse) mouseAsFinger = false
        }
        if (!mouseAsFinger) return null
        val action = ev.actionMasked
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) return null
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mouseAsFinger = false
        val props = arrayOf(MotionEvent.PointerProperties().apply { ev.getPointerProperties(0, this); toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { ev.getPointerCoords(0, this) })
        return MotionEvent.obtain(
            ev.downTime, ev.eventTime, action, 1, props, coords, ev.metaState, 0,
            ev.xPrecision, ev.yPrecision, ev.deviceId, ev.edgeFlags, android.view.InputDevice.SOURCE_TOUCHSCREEN, ev.flags,
        )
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

    /**
     * ValFlix opened again while it's already running, with this as a second copy on top (some launchers do that).
     * From its icon: this one goes, and what was there shows again, a paused video too. For a title or a search
     * (TV home rows, voice): handed to the first copy, which closes a player left open over it.
     */
    private fun secondCopy(): Boolean {
        if (isTaskRoot) return false
        val ours = runCatching {
            (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).appTasks
                .any { @Suppress("DEPRECATION") (it.taskInfo.id == taskId) && it.taskInfo.baseActivity?.className == MainActivity::class.java.name }
        }.getOrDefault(true)
        com.adamsbuilds.valflix.core.AppLog.i("app", "opened again while already running (${intent.action?.substringAfterLast('.')}${if (ours) "" else ", inside another app"})")
        finish()
        // A title or search goes to the first copy; opened inside another app's own screens, it moves to ValFlix's.
        if (intent.action != android.content.Intent.ACTION_MAIN) runCatching {
            startActivity(android.content.Intent(intent).setClass(this, MainActivity::class.java).setFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } else if (!ours) runCatching {
            startActivity(android.content.Intent(intent).setClass(this, MainActivity::class.java).setFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return true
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
        if (secondCopy()) return
        WindowCompat.setDecorFitsSystemWindows(window, false)
        com.adamsbuilds.valflix.tv.Launch.handle(intent)
        graph.updater.noteStart(intent)
        com.adamsbuilds.valflix.tv.WatchNext.sync(this, graph.prefs)
        setContent {
            ValFlixTheme { App() }
        }
    }
}
