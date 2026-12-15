package com.tabwatch.tablet

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasBlePermissions()) {
            TabletBleServerService.start(applicationContext)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TabletRepository.init(applicationContext)
        if (hasBlePermissions()) {
            TabletBleServerService.start(applicationContext)
        }
        requestNecessaryPermissions()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color.Black
                ) {
                    TabletDashboardScreen()
                }
            }
        }
    }

    private fun hasBlePermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestNecessaryPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }
}

@Composable
fun TabletDashboardScreen() {
    val context = LocalContext.current
    val bleRunning by TabletRepository.bleRunning.collectAsState()
    val watchName by TabletRepository.connectedWatchName.collectAsState()
    val watchAddr by TabletRepository.connectedWatchAddress.collectAsState()
    val approvedWatchName by TabletRepository.approvedWatchName.collectAsState()
    val pendingWatches by TabletRepository.pendingWatches.collectAsState()
    val notifActive by TabletRepository.notificationAccessActive.collectAsState()
    val accActive by TabletRepository.accessibilityActive.collectAsState()
    val state by TabletRepository.tabletState.collectAsState()
    val notes by TabletRepository.receivedNotes.collectAsState()
    val logs by TabletRepository.eventLogs.collectAsState()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "TABWATCH • BLE GATT",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF71717A)
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Tab S10 Lite  ↔  Watch 7",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (watchName != null) Color.White else Color(0xFF141416))
                        .border(1.dp, if (watchName != null) Color.White else Color(0xFF27272A), RoundedCornerShape(999.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (watchName != null) Color.Black else Color(0xFF71717A))
                    )
                    Text(
                        text = if (watchName != null) "BAĞLI • $watchName" else if (bleRunning) "BLE YAYINDA" else "KAPALI",
                        color = if (watchName != null) Color.Black else Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }
        }

        item {
            WatchPairingCard(
                bleRunning = bleRunning,
                watchName = watchName,
                watchAddr = watchAddr,
                approvedWatchName = approvedWatchName,
                pendingWatches = pendingWatches,
                onDisconnectOrRefresh = {
                    TabletBleServerService.disconnectAndRestartAdvertise(context)
                },
                onUnpair = {
                    TabletBleServerService.unpairAndReset(context)
                },
                onApproveWatch = { item ->
                    TabletBleServerService.approvePendingWatch(context, item.address, item.name)
                },
                onRejectWatch = { item ->
                    TabletBleServerService.rejectPendingWatch(item.address)
                }
            )
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                StatusCard(
                    modifier = Modifier.weight(1f),
                    title = "PİL & SICAKLIK",
                    value = "%${state.batteryLevel}" + if (state.isCharging) " ⚡" else "",
                    subtitle = "${state.batteryTempC}°C  •  ${state.storageFreeGb} GB Boş"
                )
                StatusCard(
                    modifier = Modifier.weight(1f),
                    title = "MEDYA & SES",
                    value = "%${state.volumePercent}",
                    subtitle = if (state.mediaTitle.isNotBlank()) "${state.mediaTitle} (${state.mediaApp})" else "Medya oynatılmıyor"
                )
                StatusCard(
                    modifier = Modifier.weight(1f),
                    title = "BİLDİRİMLER",
                    value = "${state.notifications.size}",
                    subtitle = watchAddr ?: "MTU 517 Hazır"
                )
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PermissionChip(
                    modifier = Modifier.weight(1f),
                    label = "Bildirim & Medya Köprüsü",
                    active = notifActive,
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                )
                PermissionChip(
                    modifier = Modifier.weight(1f),
                    label = "Ekran Kilidi Servisi",
                    active = accActive,
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )
                Box(
                    modifier = Modifier
                        .height(50.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White)
                        .clickable {
                            TabletController.postLocalHeadsUp(
                                context,
                                "Tab S10 Lite Test",
                                "Bu bildirim BLE üzerinden Galaxy Watch 7 saatinize iletildi."
                            )
                            TabletBleServerService.requestImmediateBroadcast()
                        }
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Test Bildirimi Gönder",
                        color = Color.Black,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }
            }
        }

        item {
            Text(
                text = "SAATTEN GELEN NOTLAR VE SES KAYITLARI (${notes.size})",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF71717A)
            )
        }

        if (notes.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF111113))
                        .border(1.dp, Color(0xFF1F1F23), RoundedCornerShape(14.dp))
                        .padding(16.dp)
                ) {
                    Text(
                        text = "Saatten gönderilen notlar otomatik panoya kopyalanır, ses kayıtları ise tek dokunuşla buradan dinlenebilir.",
                        color = Color(0xFF71717A),
                        fontSize = 13.sp
                    )
                }
            }
        } else {
            items(notes) { item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF111113))
                        .border(1.dp, Color(0xFF27272A), RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.text, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        if (item.voiceFilePath != null) {
                            Text(item.voiceFilePath, color = Color(0xFF71717A), fontSize = 11.sp)
                        }
                    }
                    val actionLabel = if (item.voiceFilePath != null) "Oynat" else "Kopyala"
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White)
                            .clickable {
                                if (item.voiceFilePath != null) {
                                    TabletController.playVoiceFile(item.voiceFilePath)
                                } else {
                                    val cm = context.getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(ClipData.newPlainText("TabWatch Note", item.text))
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(actionLabel, color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }

        if (logs.isNotEmpty()) {
            item {
                Text(
                    text = "SON BLE OLAYLARI",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF71717A)
                )
            }
            items(logs.take(10)) { logLine ->
                Text(
                    text = logLine,
                    color = Color(0xFFA1A1AA),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0C0C0E))
                        .border(1.dp, Color(0xFF18181B), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
private fun WatchPairingCard(
    bleRunning: Boolean,
    watchName: String?,
    watchAddr: String?,
    approvedWatchName: String?,
    pendingWatches: List<PendingWatch>,
    onDisconnectOrRefresh: () -> Unit,
    onUnpair: () -> Unit,
    onApproveWatch: (PendingWatch) -> Unit,
    onRejectWatch: (PendingWatch) -> Unit
) {
    val isConnected = watchName != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF111113))
            .border(
                width = 1.dp,
                color = when {
                    isConnected -> Color(0xFF22C55E)
                    pendingWatches.isNotEmpty() -> Color(0xFFF59E0B)
                    else -> Color(0xFF27272A)
                },
                shape = RoundedCornerShape(16.dp)
            )
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    isConnected -> Color(0xFF4ADE80)
                                    pendingWatches.isNotEmpty() -> Color(0xFFF59E0B)
                                    bleRunning -> Color.White
                                    else -> Color(0xFF71717A)
                                }
                            )
                    )
                    Text(
                        text = "SAAT EŞLEŞTİRME & CİHAZ SEÇİMİ",
                        color = Color(0xFF71717A),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = when {
                        isConnected -> watchName!!
                        pendingWatches.isNotEmpty() -> "${pendingWatches.size} Saat Onay Bekliyor"
                        approvedWatchName != null -> "Bekleniyor: $approvedWatchName"
                        bleRunning -> "Saat Seçimi Bekleniyor (BLE Aktif)"
                        else -> "BLE Yayını Başlatılıyor..."
                    },
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = when {
                        isConnected -> watchAddr?.let { "Bağlı • $it" } ?: "BLE bağlantısı aktif"
                        pendingWatches.isNotEmpty() -> "Aşağıdan bağlanmasına izin vereceğiniz saati seçin"
                        else -> "Saatte TabWatch → Tablet Eşleştir → bu tableti seçin, ardından burada onaylayın"
                    },
                    color = Color(0xFFA1A1AA),
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (approvedWatchName != null || isConnected) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF27272A))
                            .clickable { onUnpair() }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Başka Saat Seç",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isConnected) Color(0xFF3B1212) else Color.White)
                        .border(
                            width = 1.dp,
                            color = if (isConnected) Color(0xFFEF4444) else Color.White,
                            shape = RoundedCornerShape(12.dp)
                        )
                        .clickable { onDisconnectOrRefresh() }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isConnected) "Bağlantıyı Kes" else "Yayını Yenile",
                        color = if (isConnected) Color(0xFFF87171) else Color.Black,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }
        }

        if (pendingWatches.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                pendingWatches.forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF18181B))
                            .border(1.dp, Color(0xFF3F3F46), RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text(item.address, color = Color(0xFFA1A1AA), fontSize = 11.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF22C55E))
                                    .clickable { onApproveWatch(item) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text("Seç & Bağlan", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF3B1212))
                                    .clickable { onRejectWatch(item) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text("Reddet", color = Color(0xFFF87171), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusCard(
    modifier: Modifier = Modifier,
    title: String,
    value: String,
    subtitle: String
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF111113))
            .border(1.dp, Color(0xFF27272A), RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        Text(title, color = Color(0xFF71717A), fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(6.dp))
        Text(value, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
        Spacer(modifier = Modifier.height(4.dp))
        Text(subtitle, color = Color(0xFFA1A1AA), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PermissionChip(
    modifier: Modifier = Modifier,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .height(50.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF111113))
            .border(1.dp, if (active) Color(0xFF3F3F46) else Color(0xFF7F1D1D), RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (active) Color.White else Color(0xFFEF4444))
        )
    }
}
