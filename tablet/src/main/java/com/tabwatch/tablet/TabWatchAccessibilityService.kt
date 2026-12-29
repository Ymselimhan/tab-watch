package com.tabwatch.tablet

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TabletGuardMode {
    NONE,
    FREEZE,
    BLACKOUT
}

class TabWatchAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null

    private val volumeDownTimestamps = ArrayDeque<Long>()
    private var volUpPressed = false
    private var volDownPressed = false
    private var lastVolUpDownMs = 0L
    private var lastVolDownDownMs = 0L
    private var lastComboTriggeredMs = 0L
    private var lockedForegroundPkg: String = ""
    private var lockActivatedAtMs: Long = 0L
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    volUpPressed = false
                    volDownPressed = false
                    lastVolUpDownMs = 0L
                    lastVolDownDownMs = 0L
                    lastComboTriggeredMs = 0L
                }
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    val cur = _guardMode.value
                    if (cur != TabletGuardMode.NONE) {
                        val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
                        if (intent.action == Intent.ACTION_SCREEN_ON && km?.isKeyguardLocked == true) {
                            return
                        }
                        lockActivatedAtMs = System.currentTimeMillis()
                        mainHandler.post {
                            val keyguardLocked = (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
                            val active = _guardMode.value
                            if (!keyguardLocked && active != TabletGuardMode.NONE) {
                                lockActivatedAtMs = System.currentTimeMillis()
                                showOverlayInternal(blackout = active == TabletGuardMode.BLACKOUT)
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "TabWatchGuard"

        @Volatile
        var instance: TabWatchAccessibilityService? = null
            private set

        private val _guardMode = MutableStateFlow(TabletGuardMode.NONE)
        val guardMode: StateFlow<TabletGuardMode> = _guardMode.asStateFlow()

        fun lockScreenNow(): Boolean {
            val svc = instance ?: return false
            return svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        }

        fun setGuardModeNow(mode: TabletGuardMode): Boolean {
            val svc = instance ?: return false
            svc.setGuardMode(mode)
            return true
        }

        @Suppress("DEPRECATION")
        fun wakeAndUnlockNow(): Boolean {
            val svc = instance ?: return false
            return try {
                val pm = svc.getSystemService(PowerManager::class.java)
                val wl = pm?.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "tabwatch:a11y_wakeup"
                )
                wl?.acquire(5_000L)

                val wakeIntent = Intent(svc, WakeUpActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                svc.startActivity(wakeIntent)

                Handler(Looper.getMainLooper()).postDelayed({
                    val km = svc.getSystemService(KeyguardManager::class.java)
                    if (km?.isKeyguardLocked == true) {
                        svc.swipeUpToUnlock()
                    }
                }, 250L)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        instance = this
        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(screenReceiver, filter)
            screenReceiverRegistered = true
        }
        TabletRepository.setAccessibilityActive(true)
        runCatching { TabletBleServerService.start(applicationContext) }
        TabletBleServerService.notifyTouchGuardState()
    }

    fun swipeUpToUnlock() {
        runCatching {
            val dm = resources.displayMetrics
            val cx = dm.widthPixels / 2f
            val startY = dm.heightPixels * 0.80f
            val endY = dm.heightPixels * 0.20f
            val path = Path().apply {
                moveTo(cx, startY)
                lineTo(cx, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 180L)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (_guardMode.value == TabletGuardMode.NONE || event == null) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false) return
        val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) return
        val now = System.currentTimeMillis()
        if (now - lockActivatedAtMs < 1000L) return

        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) return

        val pkg = event.packageName?.toString().orEmpty()
        val cls = event.className?.toString().orEmpty()
        val activePkg = rootInActiveWindow?.packageName?.toString().orEmpty()

        val isOwnOrEmpty = pkg.isEmpty() || pkg == packageName
        val isSafeTransient = pkg == "com.android.systemui" && (
            cls.contains("Volume", ignoreCase = true) ||
                cls.contains("Keyguard", ignoreCase = true) ||
                cls.contains("StatusBar", ignoreCase = true) ||
                cls.contains("Toast", ignoreCase = true)
            )
        if (isSafeTransient) return

        val escapedToOtherApp = lockedForegroundPkg.isNotEmpty() &&
            activePkg.isNotEmpty() &&
            activePkg != lockedForegroundPkg &&
            activePkg != packageName &&
            activePkg != "com.android.systemui"

        val escapedByEventPkg = !isOwnOrEmpty &&
            lockedForegroundPkg.isNotEmpty() &&
            pkg != lockedForegroundPkg &&
            pkg != "com.android.systemui"

        val openedRecentsOrShade = (pkg == "com.android.systemui" && (
            cls.contains("NotificationShade", ignoreCase = true) ||
                cls.contains("QuickSettings", ignoreCase = true) ||
                cls.contains("Recents", ignoreCase = true) ||
                cls.contains("Shade", ignoreCase = true)
            )) || cls.contains("Launcher", ignoreCase = true) ||
            cls.contains("Recents", ignoreCase = true)

        if (escapedToOtherApp || escapedByEventPkg || openedRecentsOrShade) {
            Log.d(TAG, "Escape detected (pkg=$pkg, active=$activePkg) -> locking screen")
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val currentMode = _guardMode.value
        val evTime = event.eventTime

        if (currentMode == TabletGuardMode.NONE) {
            if (checkVolumeCombo(event, evTime)) {
                setGuardMode(TabletGuardMode.FREEZE)
                vibrateShort()
                return true
            }
            return super.onKeyEvent(event)
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_APP_SWITCH,
            KeyEvent.KEYCODE_HOME -> return true
        }

        if (currentMode == TabletGuardMode.FREEZE &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (checkVolumeCombo(event, evTime)) {
                volumeDownTimestamps.clear()
                setGuardMode(TabletGuardMode.BLACKOUT)
                vibrateDouble()
                return true
            }
        }

        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            return true
        }

        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            volumeDownTimestamps.addLast(evTime)
            while (volumeDownTimestamps.isNotEmpty() && evTime - volumeDownTimestamps.first() > 2500L) {
                volumeDownTimestamps.removeFirst()
            }
            if (volumeDownTimestamps.size >= 5) {
                volumeDownTimestamps.clear()
                setGuardMode(TabletGuardMode.NONE)
                vibrateShort()
            }
            return true
        }

        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_UP) {
            return true
        }

        return super.onKeyEvent(event)
    }

    private fun checkVolumeCombo(event: KeyEvent, evTime: Long): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    volUpPressed = true
                    lastVolUpDownMs = evTime
                    val otherStillHeld = volDownPressed && (evTime - lastVolDownDownMs <= 1500L)
                    val otherRecent = lastVolDownDownMs > 0L && (evTime - lastVolDownDownMs <= 500L)
                    if ((otherStillHeld || otherRecent) && evTime - lastComboTriggeredMs >= 80L) {
                        volUpPressed = false
                        volDownPressed = false
                        lastVolUpDownMs = 0L
                        lastVolDownDownMs = 0L
                        lastComboTriggeredMs = evTime
                        return true
                    }
                } else if (event.action == KeyEvent.ACTION_UP) {
                    volUpPressed = false
                }
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    volDownPressed = true
                    lastVolDownDownMs = evTime
                    val otherStillHeld = volUpPressed && (evTime - lastVolUpDownMs <= 1500L)
                    val otherRecent = lastVolUpDownMs > 0L && (evTime - lastVolUpDownMs <= 500L)
                    if ((otherStillHeld || otherRecent) && evTime - lastComboTriggeredMs >= 80L) {
                        volUpPressed = false
                        volDownPressed = false
                        lastVolUpDownMs = 0L
                        lastVolDownDownMs = 0L
                        lastComboTriggeredMs = evTime
                        return true
                    }
                } else if (event.action == KeyEvent.ACTION_UP) {
                    volDownPressed = false
                }
            }
        }
        return false
    }

    fun setGuardMode(mode: TabletGuardMode) {
        mainHandler.post {
            val applied = when (mode) {
                TabletGuardMode.NONE -> {
                    lockedForegroundPkg = ""
                    lockActivatedAtMs = 0L
                    removeOverlayInternal()
                    TabletGuardMode.NONE
                }
                TabletGuardMode.FREEZE -> {
                    if (lockedForegroundPkg.isEmpty()) {
                        lockedForegroundPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
                    }
                    lockActivatedAtMs = System.currentTimeMillis()
                    if (showOverlayInternal(blackout = false)) TabletGuardMode.FREEZE else TabletGuardMode.NONE
                }
                TabletGuardMode.BLACKOUT -> {
                    if (lockedForegroundPkg.isEmpty()) {
                        lockedForegroundPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
                    }
                    lockActivatedAtMs = System.currentTimeMillis()
                    if (showOverlayInternal(blackout = true)) TabletGuardMode.BLACKOUT else TabletGuardMode.NONE
                }
            }
            _guardMode.value = applied
            TabletRepository.logEvent("TouchGuard: ${applied.name}")
            TabletBleServerService.notifyTouchGuardState()
        }
    }

    private fun showOverlayInternal(blackout: Boolean): Boolean {
        removeOverlayInternal()
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as? WindowManager)?.also {
            windowManager = it
        } ?: return false

        val blocker = View(this).apply {
            setBackgroundColor(if (blackout) Color.BLACK else Color.argb(1, 0, 0, 0))
            isClickable = true
            isFocusable = false
            isLongClickable = true
            setOnTouchListener { _, _ -> true }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_FULLSCREEN

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            if (blackout) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            screenBrightness = if (blackout) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }

        return try {
            wm.addView(blocker, params)
            overlayView = blocker
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add accessibility overlay (blackout=$blackout)", e)
            overlayView = null
            false
        }
    }

    private fun removeOverlayInternal() {
        val view = overlayView ?: return
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: Exception) {
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
    }

    private fun vibrateShort() {
        vibrateEffect(VibrationEffect.createOneShot(90L, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun vibrateDouble() {
        vibrateEffect(VibrationEffect.createWaveform(longArrayOf(0L, 65L, 70L, 65L), -1))
    }

    private fun vibrateEffect(effect: VibrationEffect) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(VIBRATOR_SERVICE) as Vibrator
                v.vibrate(effect)
            }
        } catch (_: Exception) {
        }
    }

    override fun onInterrupt() {
        removeOverlayInternal()
    }

    override fun onDestroy() {
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        removeOverlayInternal()
        if (instance === this) instance = null
        _guardMode.value = TabletGuardMode.NONE
        TabletRepository.setAccessibilityActive(false)
        TabletBleServerService.notifyTouchGuardState()
        super.onDestroy()
    }
}
