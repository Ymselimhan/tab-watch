package com.tabwatch.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object TabWatchProtocol {

    val SERVICE_UUID: UUID = UUID.fromString("e7a10001-7ab0-4700-8000-00805f9b34fb")
    val CMD_CHAR_UUID: UUID = UUID.fromString("e7a10002-7ab0-4700-8000-00805f9b34fb")
    val EVT_CHAR_UUID: UUID = UUID.fromString("e7a10003-7ab0-4700-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private const val SHARED_SECRET = "tabwatch-s10lite-watch7-ble-secret-2026"

    fun signAction(action: String, timestamp: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SHARED_SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal("$action:$timestamp".toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun verifyAction(action: String, timestamp: Long, sig: String): Boolean {
        if (sig.isBlank()) return false
        return signAction(action, timestamp).equals(sig, ignoreCase = true)
    }

    fun buildCommandJson(
        action: String,
        arg: String = "",
        extra: String = "",
        value: Int = 0
    ): String {
        val ts = System.currentTimeMillis()
        return JSONObject().apply {
            put("type", "cmd")
            put("action", action)
            put("arg", arg)
            put("extra", extra)
            put("value", value)
            put("ts", ts)
            put("sig", signAction(action, ts))
        }.toString()
    }
}

data class TabletNotificationItem(
    val key: String,
    val appName: String,
    val title: String,
    val text: String,
    val canReply: Boolean,
    val timestamp: Long
)

data class TabletAppItem(
    val packageName: String,
    val label: String
)

data class TabletState(
    val deviceName: String = "Tab S10 Lite",
    val batteryLevel: Int = 0,
    val isCharging: Boolean = false,
    val batteryTempC: Float = 0f,
    val storageFreeGb: Float = 0f,
    val storageTotalGb: Float = 0f,
    val screenOn: Boolean = true,
    val ringing: Boolean = false,
    val ringerMode: Int = 2, // 0=silent, 1=vibrate, 2=normal
    val volumePercent: Int = 50,
    val mediaPlaying: Boolean = false,
    val mediaTitle: String = "",
    val mediaArtist: String = "",
    val mediaApp: String = "",
    val notifications: List<TabletNotificationItem> = emptyList(),
    val quickApps: List<TabletAppItem> = emptyList(),
    val lastNoteStatus: String = "",
    val guardMode: String = "NONE",
    val accessibilityEnabled: Boolean = false
) {
    fun toJson(): String {
        val root = JSONObject()
        root.put("type", "state")
        root.put("deviceName", deviceName)
        root.put("batteryLevel", batteryLevel)
        root.put("isCharging", isCharging)
        root.put("batteryTempC", batteryTempC.toDouble())
        root.put("storageFreeGb", storageFreeGb.toDouble())
        root.put("storageTotalGb", storageTotalGb.toDouble())
        root.put("screenOn", screenOn)
        root.put("ringing", ringing)
        root.put("ringerMode", ringerMode)
        root.put("volumePercent", volumePercent)
        root.put("mediaPlaying", mediaPlaying)
        root.put("mediaTitle", mediaTitle)
        root.put("mediaArtist", mediaArtist)
        root.put("mediaApp", mediaApp)
        root.put("lastNoteStatus", lastNoteStatus)
        root.put("guardMode", guardMode)
        root.put("accessibilityEnabled", accessibilityEnabled)

        val notifArr = JSONArray()
        notifications.take(8).forEach { n ->
            notifArr.put(
                JSONObject().apply {
                    put("key", n.key)
                    put("app", n.appName)
                    put("title", n.title.take(60))
                    put("text", n.text.take(120))
                    put("reply", n.canReply)
                    put("ts", n.timestamp)
                }
            )
        }
        root.put("notifications", notifArr)

        val appsArr = JSONArray()
        quickApps.take(12).forEach { a ->
            appsArr.put(
                JSONObject().apply {
                    put("pkg", a.packageName)
                    put("lbl", a.label.take(24))
                }
            )
        }
        root.put("quickApps", appsArr)
        return root.toString()
    }

    companion object {
        fun fromJson(j: JSONObject): TabletState {
            val notifs = mutableListOf<TabletNotificationItem>()
            j.optJSONArray("notifications")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { n ->
                        notifs.add(
                            TabletNotificationItem(
                                key = n.optString("key", ""),
                                appName = n.optString("app", "App"),
                                title = n.optString("title", ""),
                                text = n.optString("text", ""),
                                canReply = n.optBoolean("reply", false),
                                timestamp = n.optLong("ts", 0L)
                            )
                        )
                    }
                }
            }

            val apps = mutableListOf<TabletAppItem>()
            j.optJSONArray("quickApps")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { a ->
                        apps.add(
                            TabletAppItem(
                                packageName = a.optString("pkg", ""),
                                label = a.optString("lbl", "App")
                            )
                        )
                    }
                }
            }

            return TabletState(
                deviceName = j.optString("deviceName", "Tab S10 Lite"),
                batteryLevel = j.optInt("batteryLevel", 0),
                isCharging = j.optBoolean("isCharging", false),
                batteryTempC = j.optDouble("batteryTempC", 0.0).toFloat(),
                storageFreeGb = j.optDouble("storageFreeGb", 0.0).toFloat(),
                storageTotalGb = j.optDouble("storageTotalGb", 0.0).toFloat(),
                screenOn = j.optBoolean("screenOn", true),
                ringing = j.optBoolean("ringing", false),
                ringerMode = j.optInt("ringerMode", 2),
                volumePercent = j.optInt("volumePercent", 50),
                mediaPlaying = j.optBoolean("mediaPlaying", false),
                mediaTitle = j.optString("mediaTitle", ""),
                mediaArtist = j.optString("mediaArtist", ""),
                mediaApp = j.optString("mediaApp", ""),
                notifications = notifs,
                quickApps = apps,
                lastNoteStatus = j.optString("lastNoteStatus", ""),
                guardMode = j.optString("guardMode", "NONE"),
                accessibilityEnabled = j.optBoolean("accessibilityEnabled", false)
            )
        }
    }
}
