package com.tabwatch.wear

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.tabwatch.protocol.BleChunker
import com.tabwatch.protocol.BleReassembler
import com.tabwatch.protocol.TabWatchProtocol
import com.tabwatch.protocol.TabletNotificationItem
import com.tabwatch.protocol.TabletState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue

@SuppressLint("MissingPermission")
class WatchBleClientService : Service() {

    private data class PendingCommand(
        val action: String,
        val arg: String,
        val extra: String,
        val value: Int
    )

    companion object {
        private const val TAG = "WatchBleClient"
        private const val FGS_CHANNEL_ID = "tabwatch_wear_fgs"
        private const val MIRROR_CHANNEL_ID = "tabwatch_wear_mirror"
        private const val FGS_NOTIF_ID = 8101
        const val ACTION_STOP = "com.tabwatch.wear.ACTION_STOP"
        const val ACTION_UI_START = "com.tabwatch.wear.ACTION_UI_START"
        const val ACTION_DROP_NOWBAR = "com.tabwatch.wear.ACTION_DROP_NOWBAR"

        @Volatile
        private var instance: WatchBleClientService? = null
        @Volatile
        private var uiActive: Boolean = false
        private val pendingCommands = ConcurrentLinkedQueue<PendingCommand>()

        fun startIfEnabled(context: Context) {
            WatchRepository.loadNowBarPinned(context)
            onUiStarted(context)
        }

        fun onUiStarted(context: Context) {
            uiActive = true
            val pinned = WatchRepository.loadNowBarPinned(context)
            val intent = Intent(context, WatchBleClientService::class.java).apply {
                action = if (pinned) null else ACTION_UI_START
            }
            if (pinned) {
                context.startForegroundService(intent)
            } else {
                runCatching { context.startService(intent) }
            }
        }

        fun onUiStopped(context: Context) {
            uiActive = false
            if (!WatchRepository.nowBarPinned.value) {
                runCatching { context.getSystemService(NotificationManager::class.java)?.cancelAll() }
                val intent = Intent(context, WatchBleClientService::class.java).apply {
                    action = ACTION_STOP
                }
                runCatching { context.stopService(intent) }
            }
        }

        fun start(context: Context) {
            WatchRepository.setNowBarPinned(context, true)
            val intent = Intent(context, WatchBleClientService::class.java)
            context.startForegroundService(intent)
        }

        fun stopNowBar(context: Context, keepForUi: Boolean = false) {
            WatchRepository.setNowBarPinned(context, false)
            if (keepForUi && uiActive && instance != null) {
                val intent = Intent(context, WatchBleClientService::class.java).apply {
                    action = ACTION_DROP_NOWBAR
                }
                runCatching { context.startService(intent) }
                return
            }
            val intent = Intent(context, WatchBleClientService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
            runCatching { context.stopService(intent) }
        }

        fun sendCommand(
            context: Context,
            action: String,
            arg: String = "",
            extra: String = "",
            value: Int = 0
        ) {
            val svc = instance
            if (svc != null) {
                svc.enqueueCommand(action, arg, extra, value)
            } else {
                pendingCommands.add(PendingCommand(action, arg, extra, value))
                if (WatchRepository.loadNowBarPinned(context)) {
                    start(context)
                } else {
                    onUiStarted(context)
                }
            }
        }

        fun reconnectNow(context: Context? = null) {
            val svc = instance
            if (svc != null) {
                svc.forceReconnect()
            } else if (context != null) {
                onUiStarted(context)
            }
        }

        fun refreshMediaNow() {
            instance?.refreshNowBarAndMedia(WatchRepository.tabletState.value)
        }

        fun pairAndConnect(context: Context, address: String, name: String) {
            WatchRepository.savePairedTablet(context, address, name)
            WatchRepository.clearDiscovered()
            val svc = instance
            if (svc != null) {
                svc.connectToAddress(address)
            } else {
                onUiStarted(context)
            }
        }

        fun unpairAndRescan(context: Context) {
            WatchRepository.clearPairedTablet(context)
            WatchRepository.clearDiscovered()
            val svc = instance
            if (svc != null) {
                svc.disconnectAndRescan()
            } else {
                onUiStarted(context)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scanner: BluetoothLeScanner? = null
    private var activeGatt: BluetoothGatt? = null
    private var cmdCharacteristic: BluetoothGattCharacteristic? = null
    private var negotiatedMtu: Int = 23
    private val reassembler = BleReassembler()
    private val writeMutex = Mutex()
    @Volatile
    private var writeDoneGate: CompletableDeferred<Int>? = null
    @Volatile
    private var isScanning = false
    @Volatile
    private var isConnecting = false
    @Volatile
    private var connectStartTimeMs = 0L
    private var watchdogJob: Job? = null
    private val seenNotifSignatures = HashMap<String, String>()
    private var initialNotifSyncDone = false
    private val serviceStartWallMs = System.currentTimeMillis()
    private lateinit var mediaBridge: WatchMediaSessionBridge
    private var lastOngoingStatusText: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        WatchRepository.init(applicationContext)
        mediaBridge = WatchMediaSessionBridge(applicationContext)
        mediaBridge.ensureInitialized()
        if (WatchRepository.loadNowBarPinned(applicationContext)) {
            startForegroundCompat()
        } else {
            ensureNotificationChannels()
        }
        startWatchdogLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(FGS_NOTIF_ID)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_DROP_NOWBAR) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(FGS_NOTIF_ID)
            refreshNowBarAndMedia(WatchRepository.tabletState.value)
            if (!uiActive) {
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val pinned = WatchRepository.nowBarPinned.value
        if (!pinned && !uiActive && intent?.action != ACTION_UI_START) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(FGS_NOTIF_ID)
            stopSelf()
            return START_NOT_STICKY
        }
        if (pinned) {
            startForegroundCompat()
        } else {
            ensureNotificationChannels()
        }
        if (intent?.action == ACTION_UI_START) {
            failedScanCount = 0
            scanPauseUntilMs = 0L
        }
        if (!WatchRepository.connected.value && !isConnecting) {
            startBleScan()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!WatchRepository.nowBarPinned.value) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(FGS_NOTIF_ID)
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        watchdogJob?.cancel()
        stopBleScan()
        closeGatt()
        mediaBridge.release()
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancelAll()
        }
        WatchRepository.setConnection(false, "KAPALI")
        scope.cancel()
        super.onDestroy()
    }

    private fun computeOngoingStatusString(state: TabletState): String {
        return when {
            WatchRepository.pairedAddress.value == null -> "Tablet Eşleştirme"
            !WatchRepository.connected.value -> "${WatchRepository.pairedName.value ?: "Tablet"} Aranıyor"
            state.mediaTitle.isNotBlank() -> "Tab: ${state.mediaTitle.take(20)}"
            else -> "Tab %${state.batteryLevel} • ${state.batteryTempC}°C"
        }
    }

    private fun buildOngoingNotification(state: TabletState): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val statusString = computeOngoingStatusString(state)
        lastOngoingStatusText = statusString

        val builder = NotificationCompat.Builder(this, FGS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("TabWatch")
            .setContentText(statusString)
            .setContentIntent(pi)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        val ongoingStatus = Status.Builder()
            .addTemplate("#status#")
            .addPart("status", Status.TextPart(statusString))
            .build()

        val ongoingActivity = OngoingActivity.Builder(applicationContext, FGS_NOTIF_ID, builder)
            .setAnimatedIcon(R.drawable.ic_launcher_foreground)
            .setStaticIcon(R.drawable.ic_launcher_foreground)
            .setTouchIntent(pi)
            .setStatus(ongoingStatus)
            .build()

        ongoingActivity.apply(applicationContext)
        return builder.build()
    }

    private fun ensureNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(FGS_CHANNEL_ID, "TabWatch Now Bar", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(MIRROR_CHANNEL_ID, "Tablet Bildirimleri", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun startForegroundCompat() {
        ensureNotificationChannels()

        val notif = buildOngoingNotification(WatchRepository.tabletState.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(FGS_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(FGS_NOTIF_ID, notif)
        }
    }

    private fun refreshNowBarAndMedia(state: TabletState) {
        val pinned = WatchRepository.nowBarPinned.value
        mediaBridge.updateFromState(
            state = state,
            nowBarEnabled = pinned
        )
        if (pinned) {
            val nextStatus = computeOngoingStatusString(state)
            if (nextStatus != lastOngoingStatusText) {
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(FGS_NOTIF_ID, buildOngoingNotification(state))
            }
        }
    }

    private var lastScanStartMs = 0L
    private var scanPauseUntilMs = 0L
    private var failedScanCount = 0

    private fun startWatchdogLoop() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                refreshNowBarAndMedia(WatchRepository.tabletState.value)
                val now = android.os.SystemClock.elapsedRealtime()
                if (isConnecting && now - connectStartTimeMs > 6500L) {
                    Log.w(TAG, "GATT connection timed out after 6.5s, resetting and rescanning")
                    isConnecting = false
                    closeGatt()
                }
                if (!WatchRepository.connected.value && !isConnecting) {
                    if (isScanning) {
                        // If scanning for > 7s with no hit, pause scan to conserve radio battery
                        if (now - lastScanStartMs > 7000L) {
                            stopBleScan()
                            failedScanCount++
                            // 5 başarısız taramadan sonra (~2 dk) tarama aralığını 2 dakikaya çıkar, pili koru
                            val pauseDuration = if (failedScanCount >= 5) 120_000L else 20_000L
                            scanPauseUntilMs = now + pauseDuration
                            if (failedScanCount >= 5 && WatchRepository.statusText.value != "TABLET UZAKTA") {
                                WatchRepository.setConnection(false, "TABLET UZAKTA")
                            }
                        }
                    } else if (now >= scanPauseUntilMs) {
                        startBleScan()
                    }
                } else if (WatchRepository.connected.value) {
                    failedScanCount = 0
                    if (isScanning) stopBleScan()
                    runCatching { activeGatt?.readRemoteRssi() }
                }
                delay(5000L)
            }
        }
    }

    fun forceReconnect() {
        scope.launch {
            failedScanCount = 0
            stopBleScan()
            closeGatt()
            scanPauseUntilMs = 0L
            if (WatchRepository.pairedAddress.value == null) {
                WatchRepository.clearDiscovered()
            }
            WatchRepository.setConnection(false, "TARANIYOR...")
            delay(300L)
            startBleScan()
        }
    }

    fun connectToAddress(address: String) {
        scope.launch {
            failedScanCount = 0
            scanPauseUntilMs = 0L
            stopBleScan()
            closeGatt()
            val bm = getSystemService(BluetoothManager::class.java)
            val adapter = bm?.adapter
            if (adapter != null && adapter.isEnabled) {
                val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull()
                if (device != null) {
                    connectToTablet(device)
                    return@launch
                }
            }
            delay(300L)
            startBleScan()
        }
    }

    fun disconnectAndRescan() {
        scope.launch {
            failedScanCount = 0
            scanPauseUntilMs = 0L
            isConnecting = false
            stopBleScan()
            closeGatt()
            WatchRepository.setConnection(false, "EŞLEŞTİRME BEKLENİYOR")
            refreshNowBarAndMedia(WatchRepository.tabletState.value)
            delay(300L)
            startBleScan()
        }
    }

    private fun startBleScan() {
        if (WatchRepository.connected.value || isConnecting) return
        if (isScanning) {
            stopBleScan()
        }
        val bm = getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bm.adapter ?: return
        if (!adapter.isEnabled) {
            WatchRepository.setConnection(false, "BT KAPALI")
            return
        }
        val leScanner = adapter.bluetoothLeScanner ?: return
        scanner = leScanner

        try {
            runCatching { leScanner.stopScan(scanCallback) }
            val filters = listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(TabWatchProtocol.SERVICE_UUID))
                    .build()
            )
            val settings = ScanSettings.Builder()
                .setScanMode(
                    if (WatchRepository.pairedAddress.value == null) ScanSettings.SCAN_MODE_LOW_LATENCY
                    else ScanSettings.SCAN_MODE_BALANCED
                )
                .build()
            val statusMsg = if (WatchRepository.pairedAddress.value == null) {
                "TABLETLER TARANIYOR..."
            } else {
                "TABLET ARANIYOR..."
            }
            WatchRepository.setConnection(false, statusMsg)
            isScanning = true
            lastScanStartMs = android.os.SystemClock.elapsedRealtime()
            leScanner.startScan(filters, settings, scanCallback)
            Log.i(TAG, "Started BLE scan for ${TabWatchProtocol.SERVICE_UUID}")
        } catch (e: Exception) {
            isScanning = false
            Log.e(TAG, "startBleScan failed", e)
        }
    }

    private fun stopBleScan() {
        if (!isScanning) return
        isScanning = false
        runCatching { scanner?.stopScan(scanCallback) }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            if (WatchRepository.connected.value || isConnecting) return
            val advName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                ?: runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
            val pairedAddr = WatchRepository.pairedAddress.value
            val pairedName = WatchRepository.pairedName.value
            if (pairedAddr != null) {
                val addrMatches = device.address.equals(pairedAddr, ignoreCase = true)
                val nameMatches = !pairedName.isNullOrBlank() &&
                    !advName.isNullOrBlank() &&
                    !pairedName.startsWith("Tablet (") &&
                    advName.equals(pairedName, ignoreCase = true)
                val allowRpaFallback = advName.isNullOrBlank() ||
                    pairedName.isNullOrBlank() ||
                    pairedName.startsWith("Tablet (")
                if (!addrMatches && !nameMatches && !allowRpaFallback) return
                if (!addrMatches && (nameMatches || allowRpaFallback)) {
                    // Android BLE Privacy (RPA) rotated the tablet MAC or scan response omitted device name
                    val updatedName = advName ?: pairedName ?: "Tablet (${device.address.takeLast(5)})"
                    WatchRepository.savePairedTablet(applicationContext, device.address, updatedName)
                }
                WatchRepository.setRssi(result.rssi)
                stopBleScan()
                connectToTablet(device)
            } else {
                val name = advName ?: "Tablet (${device.address.takeLast(5)})"
                WatchRepository.addOrUpdateDiscovered(device.address, name, result.rssi)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            if (errorCode == SCAN_FAILED_ALREADY_STARTED) {
                runCatching { scanner?.stopScan(this) }
            }
            Log.w(TAG, "BLE scan failed: $errorCode")
        }
    }

    private fun connectToTablet(device: BluetoothDevice) {
        isConnecting = true
        connectStartTimeMs = android.os.SystemClock.elapsedRealtime()
        WatchRepository.setConnection(false, "BAĞLANIYOR...")
        Log.i(TAG, "Connecting to Tablet BLE GATT: ${device.address}")
        closeGatt()
        activeGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGatt(alreadyDisconnected: Boolean = false) {
        runCatching {
            if (!alreadyDisconnected) {
                activeGatt?.disconnect()
            }
            activeGatt?.close()
        }
        activeGatt = null
        cmdCharacteristic = null
        negotiatedMtu = 23
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== activeGatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "Connected to Tablet GATT, requesting MTU 517")
                WatchRepository.setConnection(false, "BAĞLANIYOR...")
                val mtuRequested = gatt.requestMtu(517)
                if (!mtuRequested) {
                    gatt.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "Disconnected from Tablet GATT (status=$status)")
                isConnecting = false
                failedScanCount = 0
                scanPauseUntilMs = 0L
                WatchRepository.setConnection(false, "BAĞLANTI KOPTU")
                refreshNowBarAndMedia(WatchRepository.tabletState.value)
                TabWatchTileService.requestUpdate(this@WatchBleClientService)
                closeGatt(alreadyDisconnected = true)
                scope.launch {
                    delay(1200L)
                    if (!WatchRepository.connected.value && !isConnecting) {
                        startBleScan()
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
            }
            Log.i(TAG, "Negotiated MTU=$negotiatedMtu, discovering services")
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== activeGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                isConnecting = false
                closeGatt()
                return
            }
            val service = gatt.getService(TabWatchProtocol.SERVICE_UUID)
            val cmd = service?.getCharacteristic(TabWatchProtocol.CMD_CHAR_UUID)
            val evtChar = service?.getCharacteristic(TabWatchProtocol.EVT_CHAR_UUID)
            if (service == null || cmd == null || evtChar == null) {
                Log.w(TAG, "Required TabWatch GATT service or characteristics missing")
                isConnecting = false
                closeGatt()
                return
            }
            cmdCharacteristic = cmd
            gatt.setCharacteristicNotification(evtChar, true)
            val cccd = evtChar.getDescriptor(TabWatchProtocol.CCCD_UUID)
            if (cccd == null) {
                Log.w(TAG, "EVT CCCD descriptor missing")
                isConnecting = false
                closeGatt()
                return
            }
            val writeStarted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            if (!writeStarted) {
                Log.w(TAG, "Failed to initiate CCCD writeDescriptor")
                isConnecting = false
                closeGatt()
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (gatt !== activeGatt) return
            if (descriptor.uuid != TabWatchProtocol.CCCD_UUID) return
            isConnecting = false
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val label = WatchRepository.pairedName.value?.uppercase() ?: "TABLET"
                WatchRepository.setConnection(true, label)
                vibrateWatchTick(this@WatchBleClientService, strong = true)
                refreshNowBarAndMedia(WatchRepository.tabletState.value)
                TabWatchTileService.requestUpdate(this@WatchBleClientService)
                enqueueCommand("ping")
                while (true) {
                    val pending = pendingCommands.poll() ?: break
                    enqueueCommand(pending.action, pending.arg, pending.extra, pending.value)
                }
                gatt.readRemoteRssi()
            } else {
                Log.w(TAG, "CCCD write failed with status=$status")
                closeGatt()
            }
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (gatt !== activeGatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                WatchRepository.setRssi(rssi)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== activeGatt) return
            handleIncomingChunk(value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (gatt !== activeGatt) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value ?: return
                handleIncomingChunk(bytes)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (gatt !== activeGatt) return
            val gate = writeDoneGate
            writeDoneGate = null
            gate?.complete(status)
        }
    }

    private fun handleIncomingChunk(bytes: ByteArray) {
        val fullJson = reassembler.onChunkReceived(bytes) ?: return
        try {
            val obj = JSONObject(fullJson)
            if (obj.optString("type") == "state") {
                val newState = TabletState.fromJson(obj)
                checkNewNotifications(newState.notifications)
                WatchRepository.updateTabletState(newState)
                refreshNowBarAndMedia(newState)
                TabWatchTileService.requestUpdate(this)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed parsing incoming tablet state", e)
        }
    }

    private fun notifIdForKey(key: String): Int {
        val h = key.hashCode() and 0x7FFFFFFF
        return if (h == FGS_NOTIF_ID || h == 0) FGS_NOTIF_ID + 1 + (h and 0xFF) else h
    }

    private fun checkNewNotifications(notifs: List<TabletNotificationItem>) {
        if (!initialNotifSyncDone) {
            notifs.forEach { seenNotifSignatures[it.key] = "${it.title}|${it.text}|${it.timestamp}" }
            initialNotifSyncDone = true
            return
        }
        if (seenNotifSignatures.size > 200) {
            seenNotifSignatures.clear()
        }
        val nm = getSystemService(NotificationManager::class.java)
        for (item in notifs) {
            val sig = "${item.title}|${item.text}|${item.timestamp}"
            if (seenNotifSignatures[item.key] != sig) {
                seenNotifSignatures[item.key] = sig
                // Eski bildirimler (ör. başka uygulama kapanınca ilk 8'e geri girenler) saati tekrar titretmesin
                if (item.timestamp > 0L && item.timestamp < serviceStartWallMs - 15_000L) {
                    continue
                }
                vibrateWatchTick(this, strong = true)
                val notifId = notifIdForKey(item.key)
                val pi = PendingIntent.getActivity(
                    this,
                    notifId,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val n = NotificationCompat.Builder(this, MIRROR_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("${item.appName}: ${item.title}")
                    .setContentText(item.text)
                    .setContentIntent(pi)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .build()
                nm?.notify(notifId, n)
            }
        }
    }

    fun enqueueCommand(action: String, arg: String = "", extra: String = "", value: Int = 0) {
        scope.launch {
            val json = TabWatchProtocol.buildCommandJson(action, arg, extra, value)

            writeMutex.withLock {
                val gatt = activeGatt ?: return@withLock
                val char = cmdCharacteristic ?: return@withLock
                val chunks = BleChunker.encode(json, negotiatedMtu)
                for (chunk in chunks) {
                    val gate = CompletableDeferred<Int>()
                    writeDoneGate = gate
                    val started = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeCharacteristic(
                                char,
                                chunk,
                                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            ) == BluetoothStatusCodes.SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            @Suppress("DEPRECATION")
                            char.value = chunk
                            @Suppress("DEPRECATION")
                            gatt.writeCharacteristic(char)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "writeCharacteristic error: ${e.message}")
                        false
                    }
                    if (!started) {
                        if (writeDoneGate === gate) writeDoneGate = null
                        return@withLock
                    }
                    val writeStatus = withTimeoutOrNull(450L) { gate.await() }
                    if (writeDoneGate === gate) writeDoneGate = null
                    if (writeStatus == null || writeStatus != BluetoothGatt.GATT_SUCCESS) {
                        return@withLock
                    }
                    delay(8L)
                }
            }
        }
    }
}

fun vibrateWatchTick(context: Context, strong: Boolean = false) {
    runCatching {
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (strong) {
            vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 45, 40, 65), -1))
        } else {
            vib?.vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
}
