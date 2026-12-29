package com.tabwatch.wear

import android.Manifest
import android.app.RemoteInput
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.tabwatch.protocol.TabletAppItem
import com.tabwatch.protocol.TabletNotificationItem
import com.tabwatch.protocol.TabletState

class MainActivity : ComponentActivity() {

    private var lastRotaryMs = 0L
    @Volatile
    private var currentPage: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchRepository.init(applicationContext)
        requestWatchPermissions()
        WatchBleClientService.startIfEnabled(applicationContext)

        setContent {
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    TabWatchWearApp(onPageChanged = { currentPage = it })
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        WatchBleClientService.onUiStarted(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        if (!WatchRepository.connected.value) {
            WatchBleClientService.onUiStarted(applicationContext)
        } else {
            WatchBleClientService.sendCommand(applicationContext, "ping")
        }
    }

    override fun onStop() {
        super.onStop()
        WatchBleClientService.onUiStopped(applicationContext)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if ((currentPage == 0 || currentPage == 2) &&
            ev.action == MotionEvent.ACTION_SCROLL &&
            (ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) || ev.isFromSource(InputDevice.SOURCE_CLASS_POINTER))
        ) {
            val vScroll = -ev.getAxisValue(MotionEvent.AXIS_SCROLL)
            val now = System.currentTimeMillis()
            if (kotlin.math.abs(vScroll) > 0.01f && now - lastRotaryMs >= 55L) {
                lastRotaryMs = now
                val delta = if (vScroll > 0f) 5 else -5
                vibrateWatchTick(applicationContext, strong = false)
                WatchBleClientService.sendCommand(applicationContext, "step_volume", value = delta)
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun requestWatchPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 300)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 300 && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            WatchBleClientService.reconnectNow(applicationContext)
        }
    }
}

@Composable
fun TabWatchWearApp(onPageChanged: (Int) -> Unit = {}) {
    val context = LocalContext.current
    val pagerState = rememberPagerState(pageCount = { 5 })

    LaunchedEffect(pagerState.currentPage) {
        onPageChanged(pagerState.currentPage)
    }

    val connected by WatchRepository.connected.collectAsState()
    val statusText by WatchRepository.statusText.collectAsState()
    val rssi by WatchRepository.rssi.collectAsState()
    val state by WatchRepository.tabletState.collectAsState()
    val voiceStatus by WatchRepository.voiceStatus.collectAsState()
    val pairedAddress by WatchRepository.pairedAddress.collectAsState()
    val pairedName by WatchRepository.pairedName.collectAsState()
    val discoveredTablets by WatchRepository.discoveredTablets.collectAsState()

    if (pairedAddress == null) {
        PairingScreen(
            discoveredTablets = discoveredTablets,
            statusText = statusText
        )
        return
    }

    var pendingReplyKey by remember { mutableStateOf<String?>(null) }

    val remoteInputLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data ?: return@rememberLauncherForActivityResult
        val results = RemoteInput.getResultsFromIntent(data) ?: return@rememberLauncherForActivityResult
        val text = results.getCharSequence("watch_text_input")?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            val replyKey = pendingReplyKey
            if (replyKey != null) {
                WatchBleClientService.sendCommand(context, "reply_notif", arg = replyKey, extra = text)
            } else {
                WatchBleClientService.sendCommand(context, "send_note", arg = text)
            }
            vibrateWatchTick(context, strong = true)
        }
        pendingReplyKey = null
    }

    fun launchWatchTextInput(promptTitle: String, replyKey: String? = null) {
        pendingReplyKey = replyKey
        val remoteInputs = arrayOf(
            RemoteInput.Builder("watch_text_input")
                .setLabel(promptTitle)
                .build()
        )
        val intent = Intent("android.support.wearable.input.action.REMOTE_INPUT").apply {
            putExtra("android.support.wearable.input.extra.REMOTE_INPUTS", remoteInputs)
            putExtra("android.support.wearable.input.extra.TITLE", promptTitle)
        }
        runCatching { remoteInputLauncher.launch(intent) }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            when (page) {
                0 -> ControlAndStatusPage(connected, statusText, rssi, state, pairedName)
                1 -> TouchGuardPage(connected, state)
                2 -> MediaAndRotaryPage(state)
                3 -> NotificationsMirrorPage(
                    notifications = state.notifications,
                    onReplyClick = { item -> launchWatchTextInput("${item.appName} Yanıtla", item.key) }
                )
                4 -> AppsAndNotesPage(
                    apps = state.quickApps,
                    voiceStatus = voiceStatus,
                    onWriteNote = { launchWatchTextInput("Tablete Not / Pano Gönder", null) }
                )
            }
        }

        // Minimalist Alt Sayfa Göstergesi (system-monitor & proximity-lock ile birebir aynı)
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            repeat(5) { index ->
                Box(
                    modifier = Modifier
                        .width(if (pagerState.currentPage == index) 10.dp else 4.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(if (pagerState.currentPage == index) Color.White else Color(0xFF3F3F46))
                )
            }
        }
    }
}

@Composable
private fun PairingScreen(
    discoveredTablets: List<DiscoveredTablet>,
    statusText: String
) {
    val context = LocalContext.current
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 22.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Text(
                text = "Tablet Eşleştir",
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
                textAlign = TextAlign.Center
            )
        }
        item {
            Text(
                text = "Tablette TabWatch'ı açın",
                fontSize = 9.5.sp,
                color = Color(0xFFA1A1AA),
                textAlign = TextAlign.Center
            )
        }
        item {
            Spacer(modifier = Modifier.height(2.dp))
            MonoPillButton(
                modifier = Modifier.fillMaxWidth(0.75f),
                title = if (discoveredTablets.isEmpty()) "TARA" else "YENİLE",
                filled = true,
                onClick = {
                    vibrateWatchTick(context)
                    WatchBleClientService.reconnectNow(context)
                }
            )
        }
        if (discoveredTablets.isEmpty()) {
            item {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = statusText,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF71717A),
                    textAlign = TextAlign.Center
                )
            }
        } else {
            items(discoveredTablets, key = { it.address }) { tablet ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF141416))
                        .border(1.dp, Color(0xFF27272A), RoundedCornerShape(12.dp))
                        .clickable {
                            vibrateWatchTick(context, strong = true)
                            WatchBleClientService.pairAndConnect(context, tablet.address, tablet.name)
                        }
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = tablet.name,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${tablet.rssi} dBm",
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFA1A1AA),
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun ControlAndStatusPage(
    connected: Boolean,
    statusText: String,
    rssi: Int,
    state: TabletState,
    pairedName: String?
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable {
                    vibrateWatchTick(context)
                    if (connected) {
                        WatchBleClientService.sendCommand(context, "ping")
                    } else {
                        WatchBleClientService.reconnectNow(context)
                    }
                }
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (connected) Color.White else Color(0xFF71717A))
            )
            Text(
                text = if (connected) "${pairedName?.uppercase() ?: "TABLET"} • ${rssi}dBm" else statusText,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFA1A1AA),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(2.dp))

        Text(
            text = "%${state.batteryLevel}" + if (state.isCharging) " ⚡" else "",
            fontSize = 28.sp,
            fontWeight = FontWeight.ExtraBold,
            color = Color.White
        )
        Text(
            text = "${state.batteryTempC}°C  •  ${state.storageFreeGb} GB Boş",
            fontSize = 9.5.sp,
            color = Color(0xFFA1A1AA)
        )

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MonoPillButton(
                modifier = Modifier.weight(1f),
                title = "UYANDIR",
                filled = true,
                onClick = {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "wake_screen")
                }
            )
            MonoPillButton(
                modifier = Modifier.weight(1f),
                title = "KİLİTLE",
                filled = false,
                onClick = {
                    vibrateWatchTick(context, strong = true)
                    WatchBleClientService.sendCommand(context, "lock_screen")
                }
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MonoPillButton(
                modifier = Modifier.weight(1f),
                title = if (state.ringing) "DURDUR" else "ÇALDIR",
                filled = state.ringing,
                onClick = {
                    vibrateWatchTick(context, strong = true)
                    WatchBleClientService.sendCommand(context, "ring_toggle")
                }
            )
            val ringerLabel = when (state.ringerMode) {
                0 -> "SESSİZ"
                1 -> "TİTREŞİM"
                else -> "SESLİ"
            }
            MonoPillButton(
                modifier = Modifier.weight(1f),
                title = ringerLabel,
                filled = false,
                onClick = {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "cycle_ringer")
                }
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        val nowBarPinned by WatchRepository.nowBarPinned.collectAsState()
        Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (nowBarPinned) Color(0xFF142416) else Color(0xFF141416))
                    .border(1.dp, if (nowBarPinned) Color(0xFF22C55E) else Color(0xFF27272A), RoundedCornerShape(10.dp))
                    .clickable {
                        vibrateWatchTick(context, strong = true)
                        if (nowBarPinned) {
                            WatchBleClientService.stopNowBar(context, keepForUi = true)
                        } else {
                            WatchBleClientService.start(context)
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (nowBarPinned) "NOW BAR: AÇIK" else "NOW BAR: KAPALI",
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (nowBarPinned) Color(0xFF4ADE80) else Color(0xFF71717A)
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF3B1212))
                    .border(1.dp, Color(0xFFEF4444), RoundedCornerShape(10.dp))
                    .clickable {
                        vibrateWatchTick(context, strong = true)
                        WatchBleClientService.stopNowBar(context)
                        (context as? ComponentActivity)?.finishAndRemoveTask()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "KAPAT",
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF87171)
                )
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF141416))
                .border(1.dp, Color(0xFF27272A), RoundedCornerShape(8.dp))
                .clickable {
                    vibrateWatchTick(context, strong = true)
                    WatchBleClientService.unpairAndRescan(context)
                }
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Eşleştirmeyi Kaldır",
                fontSize = 8.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFA1A1AA)
            )
        }
    }
}

@Composable
private fun TouchGuardPage(
    connected: Boolean,
    state: TabletState
) {
    val context = LocalContext.current
    val guardMode = state.guardMode.uppercase()
    val isLocked = guardMode == "FREEZE" || guardMode == "BLACKOUT"
    val isBlackout = guardMode == "BLACKOUT"

    val statusDotColor = when {
        !connected -> Color(0xFFEF4444)
        !state.accessibilityEnabled -> Color(0xFFF59E0B)
        isLocked -> Color(0xFFEF4444)
        else -> Color(0xFF22C55E)
    }

    val statusLabel = when {
        !connected -> "Tablet bağlı değil"
        !state.accessibilityEnabled -> "Erişilebilirlik kapalı!"
        isBlackout -> "SİYAH PERDE AKTİF"
        isLocked -> "Dokunmatik DONDURULDU"
        else -> "Dokunmatik Açık"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Üst başlık + durum
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable {
                    vibrateWatchTick(context)
                    if (connected) {
                        WatchBleClientService.sendCommand(context, "ping")
                    } else {
                        WatchBleClientService.reconnectNow(context)
                    }
                }
                .padding(horizontal = 8.dp, vertical = 2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusDotColor)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "TOUCHGUARD",
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFA1A1AA)
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = statusLabel,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isLocked) Color(0xFFFCA5A5) else Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }

        // Ana Dondur / Kilidi Aç butonu
        val primaryBg = if (isLocked) Color(0xFFDC2626) else Color(0xFFF59E0B)
        val primaryFg = if (isLocked) Color.White else Color(0xFF090D16)
        val primaryLabel = if (isLocked) "🔓 KİLİDİ AÇ" else "🔒 DONDUR"

        Box(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .height(48.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(primaryBg)
                .clickable {
                    vibrateWatchTick(context, strong = true)
                    WatchBleClientService.sendCommand(context, "guard_freeze", arg = "toggle")
                },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = primaryLabel,
                color = primaryFg,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }

        // Alt ikili butonlar: Siyah Perde + Ekranı Kilitle
        Row(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (isBlackout) Color(0xFF7C3AED) else Color(0xFF1E293B))
                    .clickable {
                        vibrateWatchTick(context, strong = true)
                        WatchBleClientService.sendCommand(context, "guard_blackout", arg = "toggle")
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (isBlackout) "Perdeyi Aç" else "🌙 Siyah",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF1E293B))
                    .clickable {
                        vibrateWatchTick(context, strong = true)
                        WatchBleClientService.sendCommand(context, "lock_screen")
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "📱 Kilitle",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun MediaAndRotaryPage(state: TabletState) {
    val context = LocalContext.current

    val curVol = state.volumePercent.coerceIn(0, 100)
    val curTitle = state.mediaTitle.ifBlank { "Tablet Medya Yok" }
    val curArtist = state.mediaArtist
    val curPlaying = state.mediaPlaying

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(4.dp)) {
            val stroke = 3.dp.toPx()
            drawArc(
                color = Color(0xFF27272A),
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
            val sweep = (curVol / 100f) * 270f
            drawArc(
                color = Color.White,
                startAngle = 135f,
                sweepAngle = sweep,
                useCenter = false,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 18.dp)
        ) {
            Text(
                text = "TABLET MEDYA",
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFA1A1AA)
            )

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = curTitle,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            if (curArtist.isNotBlank()) {
                Text(
                    text = curArtist,
                    fontSize = 8.5.sp,
                    color = Color(0xFF71717A),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RoundMediaBtn("⏮") {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "media_prev")
                }
                RoundMediaBtn(
                    label = if (curPlaying) "⏸" else "▶",
                    highlight = true
                ) {
                    vibrateWatchTick(context, strong = true)
                    WatchBleClientService.sendCommand(context, "media_play_pause")
                }
                RoundMediaBtn("⏭") {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "media_next")
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                RoundMediaBtn("−") {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "step_volume", value = -7)
                }
                Text(
                    text = "SES %$curVol",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                RoundMediaBtn("+") {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "step_volume", value = 7)
                }
            }
        }
    }
}

@Composable
private fun NotificationsMirrorPage(
    notifications: List<TabletNotificationItem>,
    onReplyClick: (TabletNotificationItem) -> Unit
) {
    val context = LocalContext.current
    if (notifications.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "BİLDİRİMLER",
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFA1A1AA)
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Tablette aktif bildirim yok",
                fontSize = 11.sp,
                color = Color(0xFF71717A),
                textAlign = TextAlign.Center
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp),
        contentPadding = PaddingValues(top = 18.dp, bottom = 26.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Text(
                text = "BİLDİRİMLER (${notifications.size})",
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFA1A1AA)
            )
        }
        items(notifications, key = { it.key }) { item ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF141416))
                    .border(1.dp, Color(0xFF27272A), RoundedCornerShape(12.dp))
                    .padding(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = item.appName.uppercase(),
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFA1A1AA),
                        maxLines = 1
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (item.canReply) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.White)
                                    .clickable {
                                        vibrateWatchTick(context)
                                        onReplyClick(item)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text("Yanıtla", fontSize = 8.sp, color = Color.Black, fontWeight = FontWeight.Bold)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF27272A))
                                .clickable {
                                    vibrateWatchTick(context)
                                    WatchBleClientService.sendCommand(context, "dismiss_notif", arg = item.key)
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text("Kapat", fontSize = 8.sp, color = Color.White)
                        }
                    }
                }
                if (item.title.isNotBlank()) {
                    Text(
                        text = item.title,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (item.text.isNotBlank()) {
                    Text(
                        text = item.text,
                        fontSize = 9.sp,
                        color = Color(0xFFD4D4D8),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun AppsAndNotesPage(
    apps: List<TabletAppItem>,
    voiceStatus: String,
    onWriteNote: () -> Unit
) {
    val context = LocalContext.current
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 18.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Text(
                text = "NOT & UYGULAMALAR",
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFA1A1AA)
            )
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                MonoPillButton(
                    modifier = Modifier.weight(1f),
                    title = "NOT/PANO",
                    filled = true,
                    onClick = {
                        vibrateWatchTick(context)
                        onWriteNote()
                    }
                )
                MonoPillButton(
                    modifier = Modifier.weight(1f),
                    title = "SES KAYDI",
                    filled = false,
                    onClick = {
                        VoiceMemoHelper.toggleRecordAndSend(context, maxSeconds = 6)
                    }
                )
            }
        }

        if (voiceStatus.isNotBlank()) {
            item {
                Text(
                    text = voiceStatus,
                    fontSize = 9.sp,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            }
        }

        items(apps, key = { it.packageName }) { app ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF141416))
                    .border(1.dp, Color(0xFF27272A), RoundedCornerShape(12.dp))
                    .clickable {
                        vibrateWatchTick(context, strong = true)
                        WatchBleClientService.sendCommand(context, "launch_app", arg = app.packageName)
                    }
                    .padding(vertical = 8.dp, horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = app.label,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun MonoPillButton(
    modifier: Modifier = Modifier,
    title: String,
    filled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (filled) Color.White else Color(0xFF141416))
            .border(1.dp, if (filled) Color.White else Color(0xFF27272A), RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = title,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            color = if (filled) Color.Black else Color.White,
            maxLines = 1
        )
    }
}

@Composable
private fun RoundMediaBtn(
    label: String,
    highlight: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(if (highlight) 36.dp else 28.dp)
            .clip(CircleShape)
            .background(if (highlight) Color.White else Color(0xFF141416))
            .border(1.dp, if (highlight) Color.White else Color(0xFF27272A), CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = if (highlight) 14.sp else 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (highlight) Color.Black else Color.White
        )
    }
}
