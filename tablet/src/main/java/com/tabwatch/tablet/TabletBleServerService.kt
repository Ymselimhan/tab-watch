package com.tabwatch.tablet

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tabwatch.protocol.BleChunker
import com.tabwatch.protocol.BleReassembler
import com.tabwatch.protocol.TabWatchProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class TabletBleServerService : Service() {

    companion object {
        private const val TAG = "TabletBleServer"
        private const val CHANNEL_ID = "tabwatch_ble_server"
        private const val NOTIF_ID = 7101

        val TG_SERVICE_UUID: UUID = UUID.fromString("7a6c1100-9b4f-4c8e-a210-7c0000000001")
        val TG_CMD_CHAR_UUID: UUID = UUID.fromString("7a6c1101-9b4f-4c8e-a210-7c0000000001")
        val TG_STATE_CHAR_UUID: UUID = UUID.fromString("7a6c1102-9b4f-4c8e-a210-7c0000000001")

        @Volatile
        private var instance: TabletBleServerService? = null

        val connectedWatchName: StateFlow<String?>
            get() = TabletRepository.connectedWatchName

        fun start(context: Context) {
            val intent = Intent(context, TabletBleServerService::class.java)
            context.startForegroundService(intent)
        }

        fun disconnectAndRestartAdvertise(context: Context) {
            val svc = instance
            if (svc != null) {
                svc.disconnectAndRestartAdvertisingInternal()
            } else {
                start(context)
            }
        }

        fun approvePendingWatch(context: Context, address: String, name: String) {
            TabletRepository.approveWatch(context, address, name)
            instance?.activateApprovedWatch(address, name)
        }

        fun rejectPendingWatch(address: String) {
            TabletRepository.removePendingWatch(address)
            instance?.rejectWatchInternal(address)
        }

        fun unpairAndReset(context: Context) {
            TabletRepository.clearApprovedWatch(context)
            TabletRepository.clearPendingWatches()
            disconnectAndRestartAdvertise(context)
        }

        fun requestImmediateBroadcast() {
            instance?.triggerImmediateStatePush()
        }

        fun notifyTouchGuardState() {
            instance?.broadcastTouchGuardState()
            instance?.triggerImmediateStatePush()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var evtCharacteristic: BluetoothGattCharacteristic? = null
    private var tgStateCharacteristic: BluetoothGattCharacteristic? = null
    @Volatile
    private var tgServiceAdded = false

    private val connectedDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val subscribedDevices = ConcurrentHashMap.newKeySet<String>()
    private val tgSubscribedDevices = ConcurrentHashMap.newKeySet<String>()
    private val deviceMtus = ConcurrentHashMap<String, Int>()
    private val reassemblers = ConcurrentHashMap<String, BleReassembler>()
    private val sendMutex = Mutex()
    private val commandMutex = Mutex()
    @Volatile
    private var notifySentGate: CompletableDeferred<Int>? = null
    private var periodicJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        TabletRepository.init(applicationContext)
        if (!startForegroundCompat()) {
            stopSelf()
            return
        }
        startBleGattServerAndAdvertising()
        startPeriodicBroadcastLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startForegroundCompat()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (gattServer == null) {
            startBleGattServerAndAdvertising()
        }
        triggerImmediateStatePush()
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        periodicJob?.cancel()
        stopBle()
        scope.cancel()
        TabletRepository.setBleRunning(false)
        super.onDestroy()
    }

    private fun startForegroundCompat(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hasAdv = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            val hasConn = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (!hasAdv || !hasConn) {
                TabletRepository.logEvent("BLE izinleri bekleniyor...")
                return false
            }
        }
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "TabWatch BLE Köprüsü",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(ch)

        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("TabWatch BLE Aktif")
            .setContentText("Saat bağlantısı için hazır")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (e: SecurityException) {
            TabletRepository.logEvent("FGS izin hatası: ${e.message}")
            false
        }
    }

    private fun startBleGattServerAndAdvertising() {
        val bm = getSystemService(BluetoothManager::class.java) ?: return
        val adapter = bm.adapter ?: return
        if (!adapter.isEnabled) {
            TabletRepository.logEvent("Bluetooth kapalı!")
            return
        }

        try {
            val server = bm.openGattServer(this, gattCallback)
            val service = BluetoothGattService(
                TabWatchProtocol.SERVICE_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )

            val cmdChar = BluetoothGattCharacteristic(
                TabWatchProtocol.CMD_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )

            val evtChar = BluetoothGattCharacteristic(
                TabWatchProtocol.EVT_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val cccd = BluetoothGattDescriptor(
                TabWatchProtocol.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
            evtChar.addDescriptor(cccd)

            service.addCharacteristic(cmdChar)
            service.addCharacteristic(evtChar)
            server?.addService(service)

            gattServer = server
            evtCharacteristic = evtChar
            tgServiceAdded = false

            startAdvertising(adapter.bluetoothLeAdvertiser)
            TabletRepository.setBleRunning(true)
            TabletRepository.logEvent("BLE GATT sunucusu ve yayın başlatıldı")
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting BLE GATT server", e)
            TabletRepository.logEvent("BLE başlatma hatası: ${e.message}")
        }
    }

    private fun startAdvertising(leAdvertiser: BluetoothLeAdvertiser?) {
        if (leAdvertiser == null) {
            TabletRepository.logEvent("BLE Advertiser desteklenmiyor")
            return
        }
        advertiser = leAdvertiser
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(TabWatchProtocol.SERVICE_UUID))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        runCatching { leAdvertiser.stopAdvertising(advertiseCallback) }
        leAdvertiser.startAdvertising(settings, data, scanResponse, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Log.i(TAG, "BLE Advertising active for ${TabWatchProtocol.SERVICE_UUID}")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "BLE Advertising failed with code=$errorCode")
            TabletRepository.logEvent("BLE yayın hatası: kod $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            if (status == BluetoothGatt.GATT_SUCCESS &&
                service?.uuid == TabWatchProtocol.SERVICE_UUID &&
                !tgServiceAdded
            ) {
                tgServiceAdded = true
                addTouchGuardGattService()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val addr = device.address
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedDevices[addr] = device
                deviceMtus.putIfAbsent(addr, 23)
                reassemblers[addr] = BleReassembler()
                // Do NOT mark as connected watch yet — wait until the device actually subscribes to TabWatch EVT_CHAR_UUID
                // (prevents unrelated Bluetooth devices like phones/Continuity from appearing as connected watch).
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedDevices.remove(addr)
                val wasTabWatch = subscribedDevices.remove(addr)
                tgSubscribedDevices.remove(addr)
                deviceMtus.remove(addr)
                reassemblers.remove(addr)
                if (wasTabWatch) {
                    if (subscribedDevices.isEmpty()) {
                        TabletRepository.setConnectedWatch(null, null)
                    }
                    TabletRepository.logEvent("Saat bağlantısı kesildi ($addr)")
                    // Restart advertising to ensure immediate reconnectability
                    val bm = getSystemService(BluetoothManager::class.java)
                    startAdvertising(bm?.adapter?.bluetoothLeAdvertiser)
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            deviceMtus[device.address] = mtu
            Log.i(TAG, "MTU negotiated with ${device.address}: $mtu")
            if (subscribedDevices.contains(device.address)) {
                triggerImmediateStatePush()
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (descriptor.uuid == TabWatchProtocol.CCCD_UUID) {
                val charUuid = descriptor.characteristic?.uuid
                val enabled = value != null && (value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ||
                    value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE))
                val disabled = value != null && value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)

                if (charUuid == TG_STATE_CHAR_UUID) {
                    if (enabled) {
                        tgSubscribedDevices.add(device.address)
                        scope.launch {
                            delay(100L)
                            broadcastTouchGuardState()
                        }
                    } else if (disabled) {
                        tgSubscribedDevices.remove(device.address)
                    }
                } else {
                    if (enabled) {
                        connectedDevices[device.address] = device
                        val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
                            ?: "Saat (${device.address.takeLast(5)})"
                        val approvedAddr = TabletRepository.approvedWatchAddress.value
                        val approvedName = TabletRepository.approvedWatchName.value
                        val isApproved = when {
                            approvedAddr == null -> false
                            device.address.equals(approvedAddr, ignoreCase = true) -> true
                            !approvedName.isNullOrBlank() &&
                                !approvedName.startsWith("Saat (") &&
                                name.equals(approvedName, ignoreCase = true) -> {
                                TabletRepository.approveWatch(applicationContext, device.address, name)
                                true
                            }
                            subscribedDevices.isEmpty() && name.startsWith("Saat (") -> {
                                val keptName = approvedName?.takeIf { it.isNotBlank() } ?: name
                                TabletRepository.approveWatch(applicationContext, device.address, keptName)
                                true
                            }
                            else -> false
                        }
                        if (isApproved) {
                            subscribedDevices.add(device.address)
                            TabletRepository.setConnectedWatch(name, device.address)
                            TabletRepository.logEvent("Saat bağlandı: $name (${device.address})")
                            triggerImmediateStatePush()
                        } else {
                            TabletRepository.addPendingWatch(device.address, name)
                            TabletRepository.logEvent("Eşleştirme isteği: $name (${device.address})")
                        }
                    } else if (disabled) {
                        subscribedDevices.remove(device.address)
                        TabletRepository.removePendingWatch(device.address)
                        if (subscribedDevices.isEmpty()) {
                            TabletRepository.setConnectedWatch(null, null)
                        }
                    }
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == TabWatchProtocol.EVT_CHAR_UUID) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
                triggerImmediateStatePush()
            } else if (characteristic.uuid == TG_STATE_CHAR_UUID) {
                val payload = currentTouchGuardPayload()
                val slice = if (offset >= payload.size) ByteArray(0) else payload.copyOfRange(offset, payload.size)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (value == null) return

            if (characteristic.uuid == TG_CMD_CHAR_UUID) {
                val raw = value.toString(Charsets.UTF_8).trim()
                handleTouchGuardBleCommand(raw)
                return
            }

            if (characteristic.uuid != TabWatchProtocol.CMD_CHAR_UUID) return

            val reassembler = reassemblers.getOrPut(device.address) { BleReassembler() }
            val fullJson = reassembler.onChunkReceived(value) ?: return

            scope.launch {
                try {
                    val obj = JSONObject(fullJson)
                    val action = obj.optString("action", "")
                    val ts = obj.optLong("ts", 0L)
                    val sig = obj.optString("sig", "")
                    if (TabWatchProtocol.verifyAction(action, ts, sig)) {
                        commandMutex.withLock {
                            TabletController.handleWatchCommand(applicationContext, obj)
                            TabletController.refreshSnapshot(applicationContext)
                            broadcastCurrentState()
                        }
                    } else {
                        Log.w(TAG, "Ignored command with invalid signature: $action")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error handling watch JSON command", e)
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val gate = notifySentGate
            notifySentGate = null
            gate?.complete(status)
        }
    }

    private fun startPeriodicBroadcastLoop() {
        periodicJob?.cancel()
        periodicJob = scope.launch {
            while (isActive) {
                if (connectedDevices.isNotEmpty()) {
                    TabletController.refreshSnapshot(applicationContext)
                    broadcastCurrentState()
                    // Relaxed 12s interval when watch is actively connected
                    delay(12_000L)
                } else {
                    // Deep idle: sleep 30s when no watch is connected to allow tablet CPU/radio sleep
                    delay(30_000L)
                }
            }
        }
    }

    fun triggerImmediateStatePush() {
        scope.launch {
            TabletController.refreshSnapshot(applicationContext)
            if (connectedDevices.isNotEmpty()) {
                broadcastCurrentState()
            }
        }
    }

    private suspend fun broadcastCurrentState() {
        val server = gattServer ?: return
        val char = evtCharacteristic ?: return
        if (connectedDevices.isEmpty() || subscribedDevices.isEmpty()) return

        sendMutex.withLock {
            val stateJson = TabletRepository.tabletState.value.toJson()
            for ((addr, dev) in connectedDevices) {
                if (!subscribedDevices.contains(addr)) continue
                val mtu = deviceMtus[addr] ?: 23
                val chunks = BleChunker.encode(stateJson, mtu)
                for (chunk in chunks) {
                    val gate = CompletableDeferred<Int>()
                    notifySentGate = gate
                    val queued = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            server.notifyCharacteristicChanged(dev, char, false, chunk) == BluetoothStatusCodes_SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            char.value = chunk
                            @Suppress("DEPRECATION")
                            server.notifyCharacteristicChanged(dev, char, false)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Notify failed to $addr: ${e.message}")
                        false
                    }
                    if (!queued) {
                        if (notifySentGate === gate) notifySentGate = null
                        break
                    }
                    val status = withTimeoutOrNull(350L) { gate.await() }
                    if (notifySentGate === gate) notifySentGate = null
                    if (status == null) break
                    delay(8L)
                }
            }
        }
    }

    private fun addTouchGuardGattService() {
        val server = gattServer ?: return
        runCatching {
            val tgService = BluetoothGattService(TG_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val tgCmd = BluetoothGattCharacteristic(
                TG_CMD_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val tgState = BluetoothGattCharacteristic(
                TG_STATE_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val cccd = BluetoothGattDescriptor(
                TabWatchProtocol.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
            tgState.addDescriptor(cccd)
            tgService.addCharacteristic(tgCmd)
            tgService.addCharacteristic(tgState)
            server.addService(tgService)
            tgStateCharacteristic = tgState
            Log.i(TAG, "TouchGuard GATT service registered inside TabWatch")
        }.onFailure {
            Log.e(TAG, "Failed to register TouchGuard GATT service", it)
        }
    }

    private fun currentTouchGuardPayload(): ByteArray {
        val mode = TabWatchAccessibilityService.guardMode.value
        val enabled = TabWatchAccessibilityService.instance != null
        return "${mode.name}|${if (enabled) 1 else 0}".toByteArray(Charsets.UTF_8)
    }

    private fun broadcastTouchGuardState() {
        val server = gattServer ?: return
        val char = tgStateCharacteristic ?: return
        if (connectedDevices.isEmpty() || tgSubscribedDevices.isEmpty()) return
        val payload = currentTouchGuardPayload()
        tgSubscribedDevices.toList().forEach { addr ->
            val dev = connectedDevices[addr] ?: return@forEach
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(dev, char, false, payload)
                } else {
                    @Suppress("DEPRECATION")
                    char.value = payload
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(dev, char, false)
                }
            }
        }
    }

    private fun handleTouchGuardBleCommand(raw: String) {
        val parts = raw.split("|")
        val cmd = parts.getOrNull(0)?.lowercase().orEmpty()
        val arg = parts.getOrNull(1)?.lowercase().orEmpty()
        val svc = TabWatchAccessibilityService.instance
        Log.i(TAG, "TouchGuard BLE cmd=$cmd arg=$arg a11y=${svc != null}")

        when (cmd) {
            "freeze" -> {
                if (svc != null) {
                    val target = when (arg) {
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
                    broadcastTouchGuardState()
                }
            }
            "blackout" -> {
                if (svc != null) {
                    val target = when (arg) {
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
                    broadcastTouchGuardState()
                }
            }
            "lock_screen" -> {
                if (svc != null) {
                    TabWatchAccessibilityService.lockScreenNow()
                }
                broadcastTouchGuardState()
            }
            "status" -> {
                broadcastTouchGuardState()
            }
        }
    }

    private fun stopBle() {
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        runCatching { gattServer?.close() }
        advertiser = null
        gattServer = null
        tgStateCharacteristic = null
        tgServiceAdded = false
    }

    private fun activateApprovedWatch(address: String, name: String) {
        if (connectedDevices.containsKey(address)) {
            subscribedDevices.add(address)
            TabletRepository.setConnectedWatch(name, address)
            TabletRepository.logEvent("Saat onaylandı ve bağlandı: $name ($address)")
            triggerImmediateStatePush()
        } else {
            TabletRepository.logEvent("Saat onaylandı ($name), bağlantı bekleniyor")
        }
    }

    private fun rejectWatchInternal(address: String) {
        subscribedDevices.remove(address)
        connectedDevices.remove(address)?.let { dev ->
            runCatching { gattServer?.cancelConnection(dev) }
        }
        TabletRepository.logEvent("Saat isteği reddedildi ($address)")
    }

    private fun disconnectAndRestartAdvertisingInternal() {
        val hadConnected = connectedDevices.isNotEmpty()
        scope.launch {
            stopBle()
            TabletRepository.setConnectedWatch(null, null)
            delay(600L)
            startBleGattServerAndAdvertising()
            if (hadConnected) {
                TabletRepository.logEvent("Saat bağlantısı kesildi, BLE sunucusu yenilendi")
            } else {
                TabletRepository.logEvent("BLE yayını yenilendi")
            }
        }
    }

    private val BluetoothStatusCodes_SUCCESS = 0
}
