package com.tabwatch.wear

import android.content.Context
import com.tabwatch.protocol.TabletState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class DiscoveredTablet(
    val address: String,
    val name: String,
    val rssi: Int
)

object WatchRepository {

    private const val PREFS_NAME = "tabwatch_prefs"
    private const val KEY_PAIRED_ADDRESS = "paired_address"
    private const val KEY_PAIRED_NAME = "paired_name"

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _statusText = MutableStateFlow("TARANIYOR...")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _rssi = MutableStateFlow(-55)
    val rssi: StateFlow<Int> = _rssi.asStateFlow()

    private val _tabletState = MutableStateFlow(TabletState())
    val tabletState: StateFlow<TabletState> = _tabletState.asStateFlow()

    private val _voiceStatus = MutableStateFlow("")
    val voiceStatus: StateFlow<String> = _voiceStatus.asStateFlow()

    private val _nowBarPinned = MutableStateFlow(true)
    val nowBarPinned: StateFlow<Boolean> = _nowBarPinned.asStateFlow()

    private val _pairedAddress = MutableStateFlow<String?>(null)
    val pairedAddress: StateFlow<String?> = _pairedAddress.asStateFlow()

    private val _pairedName = MutableStateFlow<String?>(null)
    val pairedName: StateFlow<String?> = _pairedName.asStateFlow()

    private val _discoveredTablets = MutableStateFlow<List<DiscoveredTablet>>(emptyList())
    val discoveredTablets: StateFlow<List<DiscoveredTablet>> = _discoveredTablets.asStateFlow()

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _pairedAddress.value = prefs.getString(KEY_PAIRED_ADDRESS, null)
        _pairedName.value = prefs.getString(KEY_PAIRED_NAME, null)
    }

    fun savePairedTablet(context: Context, address: String, name: String) {
        _pairedAddress.value = address
        _pairedName.value = name
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PAIRED_ADDRESS, address)
            .putString(KEY_PAIRED_NAME, name)
            .apply()
    }

    fun clearPairedTablet(context: Context) {
        _pairedAddress.value = null
        _pairedName.value = null
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PAIRED_ADDRESS)
            .remove(KEY_PAIRED_NAME)
            .apply()
    }

    fun addOrUpdateDiscovered(address: String, name: String, rssi: Int) {
        _discoveredTablets.update { current ->
            val filtered = current.filterNot { it.address.equals(address, ignoreCase = true) }
            (filtered + DiscoveredTablet(address = address, name = name, rssi = rssi))
                .sortedByDescending { it.rssi }
        }
    }

    fun clearDiscovered() {
        _discoveredTablets.value = emptyList()
    }

    fun setConnection(connected: Boolean, status: String) {
        _connected.value = connected
        _statusText.value = status
    }

    fun setRssi(value: Int) {
        _rssi.value = value
    }

    fun updateTabletState(state: TabletState) {
        _tabletState.value = state
    }

    fun setVoiceStatus(status: String) {
        _voiceStatus.value = status
    }

    fun loadNowBarPinned(context: Context): Boolean {
        val pinned = context.applicationContext
            .getSharedPreferences("tabwatch_nowbar_prefs", Context.MODE_PRIVATE)
            .getBoolean("now_bar_pinned", true)
        _nowBarPinned.value = pinned
        return pinned
    }

    fun setNowBarPinned(context: Context, pinned: Boolean) {
        _nowBarPinned.value = pinned
        context.applicationContext
            .getSharedPreferences("tabwatch_nowbar_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("now_bar_pinned", pinned)
            .apply()
    }

    fun setNowBarPinned(pinned: Boolean) {
        _nowBarPinned.value = pinned
    }
}
