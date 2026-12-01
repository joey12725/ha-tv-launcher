package org.hatvlauncher.screensaver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.service.dreams.DreamService
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import java.lang.ref.WeakReference

/** System screensaver ("Daydream"). deploy.py points secure/screensaver_components here. */
class LauncherDream : DreamService() {
    private var controller: ScreensaverController? = null
    private var finishRegistered = false
    private val finishReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            finish()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        active = WeakReference(this)
        isInteractive = false
        isFullscreen = true
        isScreenBright = true
        val root = FrameLayout(this)
        setContentView(root)
        controller = ScreensaverController(this, root)
        val filter = IntentFilter(ACTION_FINISH)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(finishReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(finishReceiver, filter)
        finishRegistered = true
    }

    override fun onDreamingStarted() {
        super.onDreamingStarted()
        controller?.start()
    }

    override fun onDreamingStopped() {
        if (active?.get() === this) active = null
        if (finishRegistered) {
            finishRegistered = false
            runCatching { unregisterReceiver(finishReceiver) }
        }
        controller?.release()
        controller = null
        super.onDreamingStopped()
    }

    companion object {
        const val ACTION_FINISH = "org.hatvlauncher.DREAM_FINISH"

        @Volatile private var active: WeakReference<LauncherDream>? = null

        /** Same-process finish, so a visualizer open does not wait on the broadcast queue. */
        fun finishActive() {
            active?.get()?.finish()
        }
    }
}

/**
 * The same screensaver as an activity: used by the launcher's own idle timer, by Home Assistant
 * ("start the fireplace screensaver in the living room") and on TVs that refuse third-party dreams.
 * Any key closes it.
 */
class ScreensaverActivity : Activity() {
    private var controller: ScreensaverController? = null
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val mode = intent.getStringExtra(EXTRA_MODE)
            if (intent.action == ACTION_SWITCH && mode != null) controller?.start(mode) else finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        val root = FrameLayout(this)
        setContentView(root)
        controller = ScreensaverController(this, root)
        controller?.returnToVisualizer = intent.getBooleanExtra(EXTRA_FROM_VISUALIZER, false)
        val filter = IntentFilter().apply { addAction(ACTION_STOP); addAction(ACTION_SWITCH) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(stopReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(stopReceiver, filter)
        controller?.start(intent.getStringExtra(EXTRA_MODE))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        controller?.returnToVisualizer = intent.getBooleanExtra(EXTRA_FROM_VISUALIZER, false)
        controller?.start(intent.getStringExtra(EXTRA_MODE))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) finish()
        return true
    }

    override fun onStop() {
        super.onStop()
        finish()
    }

    override fun onDestroy() {
        unregisterReceiver(stopReceiver)
        controller?.release()
        controller = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MODE = "mode"
        /** The visualizer handed over for lack of music; music starting brings it back. */
        const val EXTRA_FROM_VISUALIZER = "from_visualizer"
        const val ACTION_STOP = "org.hatvlauncher.SCREENSAVER_STOP"
        const val ACTION_SWITCH = "org.hatvlauncher.SCREENSAVER_SWITCH"
    }
}
