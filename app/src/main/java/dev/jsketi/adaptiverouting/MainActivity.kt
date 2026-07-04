package dev.jsketi.adaptiverouting

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.jsketi.adaptiverouting.data.network.CellSignal
import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.service.RoutingForegroundService
import dev.jsketi.adaptiverouting.ui.theme.AdaptiveRoutingTheme
import dev.jsketi.adaptiverouting.vm.MainViewModel
import java.util.Locale

class MainActivity : ComponentActivity() {

    // Android 13+ POST_NOTIFICATIONS 런타임 요청
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 결과 무시 — 알림은 부가 */ }

    // 셀 메트릭 권한(FINE_LOCATION·READ_PHONE_STATE) 런타임 요청.
    // 거부돼도 앱은 동작한다 — 셀 신호만 n/a degrade (지침 §5, 산출물 A §4.1).
    private val cellPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* 결과 무시 — degrade 허용 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        maybeRequestNotificationPermission()
        maybeRequestCellPermissions()
        setContent {
            AdaptiveRoutingTheme {
                val vm: MainViewModel = viewModel()
                val running by vm.serviceRunning.collectAsState()
                val quality by vm.quality.collectAsState()
                val osDefault by vm.osDefaultPath.collectAsState()
                val wifiRssiRaw by vm.wifiRssiRaw.collectAsState()
                val cellRaw by vm.cellSignalRaw.collectAsState()
                val cellPerms by vm.cellPermsGranted.collectAsState()
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    MainScreen(
                        running = running,
                        quality = quality,
                        osDefault = osDefault,
                        wifiRssiRaw = wifiRssiRaw,
                        cellRaw = cellRaw,
                        cellPermsGranted = cellPerms,
                        onStart = { RoutingForegroundService.start(this) },
                        onStop = { RoutingForegroundService.stop(this) },
                        modifier = Modifier.padding(padding),
                    )
                }
            }
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun maybeRequestCellPermissions() {
        val perms = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.READ_PHONE_STATE,
        )
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            cellPermissionLauncher.launch(missing.toTypedArray())
        }
    }
}

@Composable
private fun MainScreen(
    running: Boolean,
    quality: Map<NetworkPath, PathQuality>,
    osDefault: NetworkPath?,
    wifiRssiRaw: Int?,
    cellRaw: CellSignal?,
    cellPermsGranted: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = if (running) "서비스 실행 중 (감지 계층 동작)" else "서비스 중지됨",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = "OS 기본 경로: ${osDefault?.let { pathLabel(it) } ?: "-"}",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onStart, enabled = !running) { Text("시작") }
            Button(onClick = onStop, enabled = running) { Text("중지") }
        }

        if (!cellPermsGranted) {
            Text(
                text = "셀 메트릭 권한 미부여 — 위치·전화 권한을 허용하면 RSRP/SINR 이 표시됩니다 (동작에는 지장 없음).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 8.dp),
            )
        }

        Spacer(Modifier.height(12.dp))

        // 경로 2개 카드 (산출물 A §11 — 데이터 확인용, 와이어프레임 완성도 불요).
        PathCard(
            title = "WiFi",
            active = osDefault == NetworkPath.WIFI,
            rawSignal = wifiRssiRaw?.let { "RSSI ${it} dBm" } ?: "RSSI n/a",
            quality = quality[NetworkPath.WIFI],
        )
        Spacer(Modifier.height(12.dp))
        PathCard(
            title = "셀룰러",
            active = osDefault == NetworkPath.CELLULAR,
            rawSignal = cellRaw?.let { cellRawLabel(it) } ?: "RSRP n/a",
            quality = quality[NetworkPath.CELLULAR],
        )
    }
}

@Composable
private fun PathCard(
    title: String,
    active: Boolean,
    rawSignal: String,
    quality: PathQuality?,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (active) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title + if (active) "  (기본)" else "",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "점수 ${quality?.score ?: "-"}",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Spacer(Modifier.height(8.dp))
            // 원시 신호 + 추정 level(x̂)
            MonoRow("원시", "$rawSignal   →   추정 ${fmt(quality?.level)}")
            // v̂ 추세 화살표 + σ_v
            MonoRow("추세 v̂", "${trendArrow(quality?.vel)} ${fmt(quality?.vel)} (σv ${fmt(quality?.sigmaV)})")
            // τ (임계 도달 예측)
            MonoRow(
                "τ",
                quality?.tauToThresholdS?.let { String.format(Locale.ROOT, "%.2f s — 전환 예정 가능", it) }
                    ?: "도달 없음",
            )
            // detector 등급
            MonoRow("detector", detectorLabel(quality?.detector))
            // warmup 상태
            MonoRow("워밍업", if (quality?.warmedUp == true) "완료" else "수렴 중")
            // reasons (백스톱·예측 사유)
            val reasons = quality?.reasons.orEmpty()
            if (reasons.isNotEmpty()) {
                MonoRow("사유", reasons.joinToString(", "))
            }
        }
    }
}

@Composable
private fun MonoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(end = 8.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
    }
}

private fun pathLabel(p: NetworkPath): String = when (p) {
    NetworkPath.WIFI -> "WiFi"
    NetworkPath.CELLULAR -> "셀룰러"
}

private fun cellRawLabel(c: CellSignal): String {
    val rsrp = c.rsrpDbm?.let { "$it dBm" } ?: "n/a"
    val sinr = c.sinrDb?.let { "$it dB" } ?: "n/a"
    return "${c.kind} RSRP $rsrp · SINR $sinr"
}

/** v̂ 부호·크기 추세 화살표 (산출물 A §11). RSSI/RSRP 는 하락이 위험, RTT 는 상승이 위험이지만
 *  대표 v̂ 는 최고 심각 채널 기준이므로 부호만 표시(방향 해석은 detector 로). */
private fun trendArrow(v: Double?): String = when {
    v == null -> "-"
    v > 0.05 -> "↑"
    v < -0.05 -> "↓"
    else -> "→"
}

private fun detectorLabel(d: DetectorLevel?): String = when (d) {
    null -> "-"
    DetectorLevel.OK -> "OK"
    DetectorLevel.PREEMPTIVE -> "PREEMPTIVE (선제)"
    DetectorLevel.DEGRADED -> "DEGRADED (열화)"
    DetectorLevel.CRITICAL -> "CRITICAL (긴급)"
}

private fun fmt(v: Double?): String = v?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "-"
