package com.tabwatch.tablet

import android.content.Context
import com.tabwatch.protocol.TabletAppItem
import com.tabwatch.protocol.TabletNotificationItem
import com.tabwatch.protocol.TabletState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PendingWatch(
    val address: String,
    val name: String
)

data class ReceivedNoteItem(
    val id: Long = System.currentTimeMillis(),
    val text: String,
    val voiceFilePath: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

object TabletRepository {

    private const val PREFS_NAME = "tabwatch_tablet_prefs"
    private const val KEY_APPROVED_ADDR = "approved_watch_address"
    private const val KEY_APPROVED_NAME = "approved_watch_name"

    private val _bleRunning = MutableStateFlow(false)
    val bleRunning: StateFlow<Boolean> = _bleRunning.asStateFlow()

    private val _connectedWatchName = MutableStateFlow<String?>(null)
    val connectedWatchName: StateFlow<String?> = _connectedWatchName.asStateFlow()

    private val _connectedWatchAddress = MutableStateFlow<String?>(null)
    val connectedWatchAddress: StateFlow<String?> = _connectedWatchAddress.asStateFlow()

    private val _approvedWatchAddress = MutableStateFlow<String?>(null)
    val approvedWatchAddress: StateFlow<String?> = _approvedWatchAddress.asStateFlow()

    private val _approvedWatchName = MutableStateFlow<String?>(null)
    val approvedWatchName: StateFlow<String?> = _approvedWatchName.asStateFlow()

    private val _pendingWatches = MutableStateFlow<List<PendingWatch>>(emptyList())
    val pendingWatches: StateFlow<List<PendingWatch>> = _pendingWatches.asStateFlow()

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _approvedWatchAddress.value = prefs.getString(KEY_APPROVED_ADDR, null)?.takeIf { it.isNotBlank() }
        _approvedWatchName.value = prefs.getString(KEY_APPROVED_NAME, null)?.takeIf { it.isNotBlank() }
    }

    fun approveWatch(context: Context, address: String, name: String) {
        _approvedWatchAddress.value = address
        _approvedWatchName.value = name
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APPROVED_ADDR, address)
            .putString(KEY_APPROVED_NAME, name)
            .apply()
        removePendingWatch(address)
    }

    fun clearApprovedWatch(context: Context) {
        _approvedWatchAddress.value = null
        _approvedWatchName.value = null
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_APPROVED_ADDR)
            .remove(KEY_APPROVED_NAME)
            .apply()
    }

    fun addPendingWatch(address: String, name: String) {
        val cur = _pendingWatches.value.toMutableList()
        val idx = cur.indexOfFirst { it.address.equals(address, ignoreCase = true) }
        val item = PendingWatch(address, name)
        if (idx >= 0) cur[idx] = item else cur.add(item)
        _pendingWatches.value = cur
    }

    fun removePendingWatch(address: String) {
        _pendingWatches.value = _pendingWatches.value.filterNot { it.address.equals(address, ignoreCase = true) }
    }

    fun clearPendingWatches() {
        _pendingWatches.value = emptyList()
    }

    private val _notificationAccessActive = MutableStateFlow(false)
    val notificationAccessActive: StateFlow<Boolean> = _notificationAccessActive.asStateFlow()

    private val _accessibilityActive = MutableStateFlow(false)
    val accessibilityActive: StateFlow<Boolean> = _accessibilityActive.asStateFlow()

    private val _tabletState = MutableStateFlow(TabletState())
    val tabletState: StateFlow<TabletState> = _tabletState.asStateFlow()

    private val _receivedNotes = MutableStateFlow<List<ReceivedNoteItem>>(emptyList())
    val receivedNotes: StateFlow<List<ReceivedNoteItem>> = _receivedNotes.asStateFlow()

    private val _eventLogs = MutableStateFlow<List<String>>(emptyList())
    val eventLogs: StateFlow<List<String>> = _eventLogs.asStateFlow()

    fun setBleRunning(running: Boolean) {
        _bleRunning.value = running
    }

    fun setConnectedWatch(name: String?, address: String?) {
        _connectedWatchName.value = name
        _connectedWatchAddress.value = address
    }

    fun setNotificationAccessActive(active: Boolean) {
        _notificationAccessActive.value = active
    }

    fun setAccessibilityActive(active: Boolean) {
        _accessibilityActive.value = active
    }

    fun updateNotifications(list: List<TabletNotificationItem>) {
        _tabletState.value = _tabletState.value.copy(notifications = list)
    }

    fun updateQuickApps(list: List<TabletAppItem>) {
        _tabletState.value = _tabletState.value.copy(quickApps = list)
    }

    fun updateState(transform: (TabletState) -> TabletState) {
        _tabletState.value = transform(_tabletState.value)
    }

    fun addReceivedNote(item: ReceivedNoteItem) {
        _receivedNotes.value = (listOf(item) + _receivedNotes.value).take(25)
    }

    fun logEvent(msg: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        _eventLogs.value = (listOf("[$time] $msg") + _eventLogs.value).take(30)
    }
}
