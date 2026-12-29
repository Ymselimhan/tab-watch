package com.tabwatch.tablet

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import com.tabwatch.protocol.TabletAppItem
import com.tabwatch.protocol.TabletState
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

object TabletController {

    private const val TAG = "TabletController"
    private const val NOTE_CHANNEL_ID = "tabwatch_notes_channel"
    private var activeRingtone: Ringtone? = null
    private var savedAlarmVolume: Int? = null
    private var cachedQuickApps: List<TabletAppItem> = emptyList()
    private var lastStorageCheckMs: Long = 0L
    private var cachedFreeGb: Float = 0f
    private var cachedTotalGb: Float = 0f

    fun refreshSnapshot(context: Context): TabletState {
        val bmIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bmIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 0
        val scale = bmIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val battPct = ((level * 100f) / scale).roundToInt().coerceIn(0, 100)
        val status = bmIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = bmIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250) ?: 250
        val tempC = (tempTenths / 10f)

        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastStorageCheckMs > 300_000L || cachedTotalGb <= 0f) {
            lastStorageCheckMs = nowMs
            runCatching {
                val stat = StatFs(Environment.getDataDirectory().path)
                cachedFreeGb = (stat.availableBytes / (1024f * 1024f * 1024f))
                cachedTotalGb = (stat.totalBytes / (1024f * 1024f * 1024f))
            }
        }
        val freeGb = cachedFreeGb
        val totalGb = cachedTotalGb

        val pm = context.getSystemService(PowerManager::class.java)
        val screenOn = pm?.isInteractive ?: true

        val am = context.getSystemService(AudioManager::class.java)
        val curVol = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 5
        val maxVol = (am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
        val volPct = ((curVol * 100f) / maxVol).roundToInt().coerceIn(0, 100)
        val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

        val notifSvc = TabWatchNotificationService.instance
        val media = notifSvc?.getMediaSnapshot(context) ?: TabWatchNotificationService.MediaSnapshot(
            playing = am?.isMusicActive == true
        )
        val notifs = notifSvc?.refreshNotifications() ?: TabletRepository.tabletState.value.notifications

        if (cachedQuickApps.isEmpty()) {
            cachedQuickApps = discoverQuickApps(context)
        }

        val current = TabletRepository.tabletState.value
        val updated = current.copy(
            deviceName = "Tab S10 Lite",
            batteryLevel = battPct,
            isCharging = charging,
            batteryTempC = tempC,
            storageFreeGb = (freeGb * 10f).roundToInt() / 10f,
            storageTotalGb = (totalGb * 10f).roundToInt() / 10f,
            screenOn = screenOn,
            ringing = activeRingtone?.isPlaying == true,
            ringerMode = ringerMode,
            volumePercent = volPct,
            mediaPlaying = media.playing,
            mediaTitle = media.title,
            mediaArtist = media.artist,
            mediaApp = media.appName,
            notifications = notifs,
            quickApps = cachedQuickApps,
            guardMode = TabWatchAccessibilityService.guardMode.value.name,
            accessibilityEnabled = TabWatchAccessibilityService.instance != null
        )
        TabletRepository.updateState { updated }
        return updated
    }

    private fun discoverQuickApps(context: Context): List<TabletAppItem> {
        val preferredPackages = listOf(
            "com.google.android.youtube" to "YouTube",
            "com.spotify.music" to "Spotify",
            "com.netflix.mediaclient" to "Netflix",
            "com.samsung.android.app.notes" to "Samsung Notes",
            "com.sec.android.gallery3d" to "Galeri",
            "com.sec.android.app.camera" to "Kamera",
            "com.sec.android.app.myfiles" to "Dosyalarım",
            "app.alextran.immich" to "Immich",
            "com.nextcloud.client" to "Nextcloud",
            "com.android.settings" to "Ayarlar"
        )
        val pm = context.packageManager
        val found = mutableListOf(
            TabletAppItem("__default_browser__", "Tarayıcı")
        )
        for ((pkg, fallbackName) in preferredPackages) {
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                val label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Exception) {
                    fallbackName
                }
                found.add(TabletAppItem(pkg, label))
            }
        }
        return found
    }

    fun handleWatchCommand(context: Context, json: JSONObject) {
        val action = json.optString("action", "")
        val arg = json.optString("arg", "")
        val extra = json.optString("extra", "")
        val value = json.optInt("value", 0)

        Log.i(TAG, "Executing watch action=$action arg=$arg value=$value")
        when (action) {
            "ping" -> {
                TabletRepository.logEvent("Saat durum senkronu istedi")
            }
            "wake_screen" -> {
                wakeScreen(context)
                TabletRepository.logEvent("Saatten ekran uyandırıldı")
            }
            "lock_screen" -> {
                val locked = TabWatchAccessibilityService.lockScreenNow()
                TabletRepository.logEvent(if (locked) "Saatten ekran kilitlendi" else "Kilit için Erişilebilirlik izni gerekli")
            }
            "guard_freeze" -> {
                val svc = TabWatchAccessibilityService.instance
                if (svc != null) {
                    val target = when (arg.lowercase()) {
                        "on" -> TabletGuardMode.FREEZE
                        "off" -> TabletGuardMode.NONE
                        else -> if (TabWatchAccessibilityService.guardMode.value != TabletGuardMode.NONE) {
                            TabletGuardMode.NONE
                        } else {
                            TabletGuardMode.FREEZE
                        }
                    }
                    svc.setGuardMode(target)
                } else {
                    TabletRepository.logEvent("TouchGuard için Erişilebilirlik izni gerekli")
                }
            }
            "guard_blackout" -> {
                val svc = TabWatchAccessibilityService.instance
                if (svc != null) {
                    val target = when (arg.lowercase()) {
                        "on" -> TabletGuardMode.BLACKOUT
                        "off" -> TabletGuardMode.NONE
                        else -> if (TabWatchAccessibilityService.guardMode.value == TabletGuardMode.BLACKOUT) {
                            TabletGuardMode.NONE
                        } else {
                            TabletGuardMode.BLACKOUT
                        }
                    }
                    svc.setGuardMode(target)
                } else {
                    TabletRepository.logEvent("TouchGuard için Erişilebilirlik izni gerekli")
                }
            }
            "ring_toggle" -> {
                val nowRinging = toggleRing(context)
                TabletRepository.logEvent(if (nowRinging) "Tableti Bul alarmı başlatıldı" else "Tableti Bul alarmı durduruldu")
            }
            "cycle_ringer" -> {
                cycleRingerMode(context)
                TabletRepository.logEvent("Ses modu değiştirildi")
            }
            "set_volume" -> {
                setMusicVolumePercent(context, value)
            }
            "step_volume" -> {
                stepMusicVolumePercent(context, value)
            }
            "media_play_pause" -> {
                dispatchMediaAction(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                TabletRepository.logEvent("Medya Oynat/Duraklat")
            }
            "media_next" -> {
                dispatchMediaAction(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                TabletRepository.logEvent("Sonraki Parça")
            }
            "media_prev" -> {
                dispatchMediaAction(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                TabletRepository.logEvent("Önceki Parça")
            }
            "dismiss_notif" -> {
                val ok = TabWatchNotificationService.instance?.dismissByKey(arg) ?: false
                TabletRepository.logEvent(if (ok) "Bildirim kapatıldı" else "Bildirim kapatılamadı")
            }
            "reply_notif" -> {
                val ok = TabWatchNotificationService.instance?.replyByKey(arg, extra) ?: false
                TabletRepository.logEvent(if (ok) "Bildirime yanıt gönderildi: $extra" else "Yanıt gönderilemedi")
            }
            "launch_app" -> {
                wakeScreen(context)
                val launched = launchApp(context, arg)
                TabletRepository.logEvent(if (launched) "Uygulama açıldı: $arg" else "Uygulama açılamadı: $arg")
            }
            "send_note" -> {
                saveNoteFromWatch(context, arg)
            }
            "send_voice" -> {
                saveVoiceMemoFromWatch(context, title = arg.ifBlank { "Sesli Not" }, base64Audio = extra)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(context: Context) {
        if (TabWatchAccessibilityService.wakeAndUnlockNow()) {
            return
        }
        try {
            val pm = context.getSystemService(PowerManager::class.java)
            val wl = pm?.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "tabwatch:wakeup"
            )
            wl?.acquire(5_000L)

            val wakeIntent = Intent(context, WakeUpActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            context.startActivity(wakeIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Wake screen failed", e)
        }
    }

    private fun toggleRing(context: Context): Boolean {
        val current = activeRingtone
        val am = context.getSystemService(AudioManager::class.java)
        if (current != null && current.isPlaying) {
            current.stop()
            activeRingtone = null
            savedAlarmVolume?.let { prev ->
                runCatching { am?.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0) }
            }
            savedAlarmVolume = null
            return false
        }
        return try {
            wakeScreen(context)
            if (am != null) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
            }
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val r = RingtoneManager.getRingtone(context, uri)
            r.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                r.isLooping = true
            }
            r.play()
            activeRingtone = r
            vibrateTablet(context)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to ring tablet", e)
            false
        }
    }

    private fun vibrateTablet(context: Context) {
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 350, 150, 350), -1))
        }
    }

    private fun cycleRingerMode(context: Context) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            val next = when (am.ringerMode) {
                AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
                AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_NORMAL
                else -> AudioManager.RINGER_MODE_NORMAL
            }
            am.ringerMode = next
        }
    }

    private fun setMusicVolumePercent(context: Context, percent: Int) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = ((percent.coerceIn(0, 100) / 100f) * max).roundToInt().coerceIn(0, max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
    }

    private fun stepMusicVolumePercent(context: Context, deltaPercent: Int) {
        if (deltaPercent == 0) return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val stepDelta = ((deltaPercent / 100f) * max).roundToInt().let {
            if (it == 0) if (deltaPercent > 0) 1 else -1 else it
        }
        val target = (cur + stepDelta).coerceIn(0, max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
    }

    private fun dispatchMediaAction(context: Context, keyCode: Int) {
        val ctrl = TabWatchNotificationService.instance?.getActiveController(context)
        if (ctrl != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    val st = ctrl.playbackState?.state
                    if (st == android.media.session.PlaybackState.STATE_PLAYING) {
                        ctrl.transportControls.pause()
                    } else {
                        ctrl.transportControls.play()
                    }
                    return
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    ctrl.transportControls.skipToNext()
                    return
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    ctrl.transportControls.skipToPrevious()
                    return
                }
            }
        }
        val am = context.getSystemService(AudioManager::class.java) ?: return
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun launchApp(context: Context, packageName: String): Boolean {
        return try {
            val pm = context.packageManager
            val targetIntent = if (packageName == "__default_browser__") {
                val probe = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com"))
                val resolvedPkg = pm.resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName
                if (!resolvedPkg.isNullOrBlank() && resolvedPkg != "android") {
                    pm.getLaunchIntentForPackage(resolvedPkg) ?: probe
                } else {
                    Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER)
                }
            } else {
                pm.getLaunchIntentForPackage(packageName)
            } ?: return false
            targetIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(targetIntent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "launchApp failed for $packageName", e)
            false
        }
    }

    private fun saveNoteFromWatch(context: Context, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("TabWatch Note", clean))
        }
        runCatching {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TabWatch")
            dir.mkdirs()
            val file = File(dir, "saat_notlari.txt")
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            file.appendText("[$stamp] $clean\n")
        }
        TabletRepository.addReceivedNote(ReceivedNoteItem(text = clean))
        TabletRepository.updateState { it.copy(lastNoteStatus = "Not alındı: ${clean.take(24)}") }
        TabletRepository.logEvent("Saatten not & pano: $clean")
        postLocalHeadsUp(context, "⌚ Saatten Not (Panoya Kopyalandı)", clean)
    }

    private fun saveVoiceMemoFromWatch(context: Context, title: String, base64Audio: String) {
        if (base64Audio.isBlank()) return
        try {
            val bytes = Base64.decode(base64Audio, Base64.DEFAULT)
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TabWatch")
            if (!dir.exists()) dir.mkdirs()
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault()).format(java.util.Date())
            val outFile = File(dir, "ses_kaydi_$stamp.m4a")
            outFile.writeBytes(bytes)

            val kb = (bytes.size / 1024f).roundToInt().coerceAtLeast(1)
            TabletRepository.addReceivedNote(
                ReceivedNoteItem(
                    text = "🎙️ $title (${kb} KB)",
                    voiceFilePath = outFile.absolutePath
                )
            )
            TabletRepository.updateState { it.copy(lastNoteStatus = "Ses kaydı alındı (${kb} KB)") }
            TabletRepository.logEvent("Saatten ses kaydı kaydedildi: ${outFile.name}")
            postLocalHeadsUp(context, "🎙️ Saatten Ses Kaydı Alındı", "${outFile.name} (${kb} KB) kaydedildi.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving voice memo", e)
            TabletRepository.logEvent("Ses kaydı hatası: ${e.message}")
        }
    }

    fun playVoiceFile(path: String) {
        runCatching {
            val mp = MediaPlayer()
            mp.setDataSource(path)
            mp.setOnCompletionListener { it.release() }
            mp.prepare()
            mp.start()
        }
    }

    fun postLocalHeadsUp(context: Context, title: String, body: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            NOTE_CHANNEL_ID,
            "TabWatch Notlar & Testler",
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(ch)
        val notif = NotificationCompat.Builder(context, NOTE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() and 0x7FFFFFFF).toInt(), notif)
    }
}
