package dev.jsketi.adaptiverouting

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeState
import dev.jsketi.adaptiverouting.data.bonding.transport.BondLegProbeStatus
import dev.jsketi.adaptiverouting.data.log.LogExporter
import dev.jsketi.adaptiverouting.data.network.CellSignal
import dev.jsketi.adaptiverouting.domain.model.DetectorLevel
import dev.jsketi.adaptiverouting.domain.model.NetworkPath
import dev.jsketi.adaptiverouting.domain.model.PathQuality
import dev.jsketi.adaptiverouting.domain.usecase.DecisionEvent
import dev.jsketi.adaptiverouting.domain.usecase.FsmState
import dev.jsketi.adaptiverouting.service.BondingFeasibilityState
import dev.jsketi.adaptiverouting.service.RoutingForegroundService
import dev.jsketi.adaptiverouting.ui.theme.AdaptiveRoutingTheme
import dev.jsketi.adaptiverouting.vm.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
                val availablePaths by vm.availablePaths.collectAsState()
                val osDefault by vm.osDefaultPath.collectAsState()
                val wifiRssiRaw by vm.wifiRssiRaw.collectAsState()
                val cellRaw by vm.cellSignalRaw.collectAsState()
                val cellPerms by vm.cellPermsGranted.collectAsState()
                val fsm by vm.fsmState.collectAsState()
                val decisionLog by vm.decisionLog.collectAsState()
                val rootAvailable by vm.rootAvailable.collectAsState()
                val appliedPath by vm.appliedPath.collectAsState()
                val reapplyCount by vm.reapplyCount.collectAsState()
                val reapplyStorm by vm.reapplyStorm.collectAsState()
                val realSwitchEnabled by vm.realSwitchEnabled.collectAsState()
                val preferenceControlAvailable by vm.preferenceControlAvailable.collectAsState()
                val diagVerbose by vm.diagVerbose.collectAsState()
                val diagLogBytes by vm.diagLogBytes.collectAsState()
                val bondingFeasibility by vm.bondingFeasibility.collectAsState()
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    MainScreen(
                        running = running,
                        quality = quality,
                        availablePaths = availablePaths,
                        osDefault = osDefault,
                        wifiRssiRaw = wifiRssiRaw,
                        cellRaw = cellRaw,
                        cellPermsGranted = cellPerms,
                        fsm = fsm,
                        decisionLog = decisionLog,
                        rootAvailable = rootAvailable,
                        appliedPath = appliedPath,
                        reapplyCount = reapplyCount,
                        reapplyStorm = reapplyStorm,
                        realSwitchEnabled = realSwitchEnabled,
                        preferenceControlAvailable = preferenceControlAvailable,
                        bondingFeasibility = bondingFeasibility,
                        diagVerbose = diagVerbose,
                        diagLogBytes = diagLogBytes,
                        onStart = { RoutingForegroundService.start(this) },
                        onStop = { RoutingForegroundService.stop(this) },
                        onSetMode = { manualPath ->
                            RoutingForegroundService.setMode(this, manualPath)
                        },
                        onSetRealSwitch = { enabled ->
                            RoutingForegroundService.setRealSwitch(this, enabled)
                        },
                        onTeardown = { RoutingForegroundService.requestTeardown(this) },
                        onSetVerbose = { enabled -> RoutingForegroundService.setVerbose(this, enabled) },
                        onExportZip = { exportAndShare(isCsv = false) },
                        onExportCsv = { exportAndShare(isCsv = true) },
                        onClearLogs = { clearLogsAndRefresh() },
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
            Manifest.permission.ACCESS_COARSE_LOCATION,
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

    /**
     * 진단 로그 내보내기(지침 §3). I/O(zip/CSV 생성)는 백그라운드에서 수행하고, 완료 시 공유 시트를 띄운다.
     * DiagLogger 인스턴스는 서비스 내부이므로 여기서는 null 을 넘긴다 — LogExporter 가 파일시스템만으로
     * 처리하되, 최신 버퍼 반영을 위해 서비스가 5s 주기 flush 를 이미 수행한다(내보내기 정확도는 tick 단위로 충분).
     */
    private fun exportAndShare(isCsv: Boolean) {
        lifecycleScope.launch {
            val intent = withContext(Dispatchers.IO) {
                if (isCsv) LogExporter.exportCsv(this@MainActivity, null)
                else LogExporter.exportZip(this@MainActivity, null)
            }
            if (intent != null) {
                startActivity(Intent.createChooser(intent, "진단 로그 공유"))
            } else {
                Toast.makeText(this@MainActivity, "내보낼 로그가 없거나 생성에 실패했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 로그 지우기(지침 §3). 백그라운드 삭제 후 사용량 갱신·토스트. */
    private fun clearLogsAndRefresh() {
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { LogExporter.clearLogs(this@MainActivity) }
            val bytes = withContext(Dispatchers.IO) { LogExporter.currentSizeBytes(this@MainActivity) }
            dev.jsketi.adaptiverouting.service.DetectionState.updateDiagLogBytes(bytes)
            Toast.makeText(this@MainActivity, "로그 $n 개 파일을 지웠습니다.", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun MainScreen(
    running: Boolean,
    quality: Map<NetworkPath, PathQuality>,
    availablePaths: Set<NetworkPath>,
    osDefault: NetworkPath?,
    wifiRssiRaw: Int?,
    cellRaw: CellSignal?,
    cellPermsGranted: Boolean,
    fsm: FsmState?,
    decisionLog: List<DecisionEvent>,
    rootAvailable: Boolean,
    appliedPath: NetworkPath?,
    reapplyCount: Int,
    reapplyStorm: Boolean,
    realSwitchEnabled: Boolean,
    preferenceControlAvailable: Boolean,
    bondingFeasibility: BondingFeasibilityState,
    diagVerbose: Boolean,
    diagLogBytes: Long,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSetMode: (NetworkPath?) -> Unit,   // null=AUTO, WIFI/CELLULAR=MANUAL 고정
    onSetRealSwitch: (Boolean) -> Unit,  // 실전환(root) 토글
    onTeardown: () -> Unit,              // 앱 소유 tether routing 원복
    onSetVerbose: (Boolean) -> Unit,     // 진단 verbose 토글
    onExportZip: () -> Unit,             // 로그 내보내기(zip)
    onExportCsv: () -> Unit,             // CSV 내보내기(튜닝용)
    onClearLogs: () -> Unit,             // 로그 지우기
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
            text = if (running) "서비스 실행 중 (감지+판정 동작)" else "서비스 중지됨",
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

        // FSM 상태 + AUTO/MANUAL 토글 (산출물 A §6·§11).
        FsmCard(fsm = fsm, running = running, onSetMode = onSetMode)

        Spacer(Modifier.height(12.dp))

        BondingFeasibilityCard(running = running, state = bondingFeasibility)

        Spacer(Modifier.height(12.dp))

        // Phase 3: root·실전환 제어 카드 (산출물 A §7·§11 — root 배너·applied·reapplyCount·원복·토글).
        RootControlCard(
            running = running,
            rootAvailable = rootAvailable,
            appliedPath = appliedPath,
            reapplyCount = reapplyCount,
            reapplyStorm = reapplyStorm,
            realSwitchEnabled = realSwitchEnabled,
            preferenceControlAvailable = preferenceControlAvailable,
            onSetRealSwitch = onSetRealSwitch,
            onTeardown = onTeardown,
        )

        Spacer(Modifier.height(12.dp))

        // 경로 2개 카드 (산출물 A §11 — 데이터 확인용, 와이어프레임 완성도 불요).
        PathCard(
            title = "WiFi",
            active = fsm?.intendedPath == NetworkPath.WIFI,
            available = NetworkPath.WIFI in availablePaths,
            rawSignal = wifiRssiRaw?.let { "RSSI ${it} dBm" } ?: "RSSI n/a",
            quality = quality[NetworkPath.WIFI].takeIf { NetworkPath.WIFI in availablePaths },
        )
        Spacer(Modifier.height(12.dp))
        PathCard(
            title = "셀룰러",
            active = fsm?.intendedPath == NetworkPath.CELLULAR,
            available = NetworkPath.CELLULAR in availablePaths,
            rawSignal = cellRaw?.let { cellRawLabel(it) } ?: "RSRP n/a",
            quality = quality[NetworkPath.CELLULAR].takeIf { NetworkPath.CELLULAR in availablePaths },
        )

        Spacer(Modifier.height(12.dp))

        // 전환 로그 리스트 (산출물 A §11 — dryRun 결정 이력, 간단 리스트).
        DecisionLogCard(decisionLog)

        Spacer(Modifier.height(12.dp))

        // 진단 카드 (지침 §3 — verbose 토글 + 내보내기·CSV·지우기 버튼 + 사용량 표시). 설정성 항목이므로 하단.
        DiagCard(
            diagVerbose = diagVerbose,
            diagLogBytes = diagLogBytes,
            onSetVerbose = onSetVerbose,
            onExportZip = onExportZip,
            onExportCsv = onExportCsv,
            onClearLogs = onClearLogs,
        )
    }
}

/**
 * 진단 카드 (지침 §3).
 *
 * - verbose 토글: ON 시 매 tick SAMPLE + SHELL stdout 전문(디버깅 정밀도↑, 로그량↑).
 * - "로그 내보내기": diag 로그 + logcat + 기기정보 zip → 공유 시트.
 * - "CSV 내보내기(튜닝용)": SAMPLE → 재생 하니스 CSV → 공유 시트.
 * - "로그 지우기": 확인 다이얼로그 후 삭제.
 * - 사용량(현재 로그 크기) 표시.
 */
@Composable
private fun DiagCard(
    diagVerbose: Boolean,
    diagLogBytes: Long,
    onSetVerbose: (Boolean) -> Unit,
    onExportZip: () -> Unit,
    onExportCsv: () -> Unit,
    onClearLogs: () -> Unit,
) {
    var showClearConfirm by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("진단", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))

            MonoRow("로그 크기", LogExporter.humanSize(diagLogBytes))

            Spacer(Modifier.height(8.dp))

            // verbose 토글.
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "상세 로깅(verbose)", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = diagVerbose, onCheckedChange = { onSetVerbose(it) })
            }
            Text(
                text = if (diagVerbose) {
                    "매 tick 샘플 + 셸 출력 전문을 기록합니다 (로그량 증가)."
                } else {
                    "평시 — 2초마다 샘플 1건, 셸 출력은 2KB 절단."
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 2.dp),
            )

            Spacer(Modifier.height(10.dp))

            // 버튼 3개.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onExportZip) { Text("로그 내보내기") }
                OutlinedButton(onClick = onExportCsv) { Text("CSV 내보내기") }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = { showClearConfirm = true }) { Text("로그 지우기") }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("로그 지우기") },
            text = { Text("저장된 진단 로그를 모두 삭제합니다. 되돌릴 수 없습니다.") },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    onClearLogs()
                }) { Text("삭제") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("취소") }
            },
        )
    }
}

/** Operator relay를 향한 Phase 0 dual-leg gate. 실제 session bonding과 명확히 구분해 표시한다. */
@Composable
private fun BondingFeasibilityCard(
    running: Boolean,
    state: BondingFeasibilityState,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "멀티패스 본딩 준비 (Phase 0)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))

            when {
                state.configurationError != null -> Text(
                    text = "릴레이 설정 오류: ${state.configurationError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                !state.configured -> Text(
                    text = "릴레이 미설정 — 빌드 시 bondProbeHost와 bondProbePort를 지정하면 검증을 시작합니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                !running -> Text(
                    text = "서비스를 시작하면 USB 테더 연결을 기다립니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                state.tetherInterface == null -> Text(
                    text = "USB 테더 PC 연결 대기 — 연결 전에는 probe와 wake lock을 사용하지 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            if (state.configured) {
                Spacer(Modifier.height(6.dp))
                MonoRow("USB 테더", state.tetherInterface ?: "없음")
                MonoRow("WiFi leg", bondLegSummary(state.wifi))
                MonoRow("Cell leg", bondLegSummary(state.cellular))
                MonoRow("화면 OFF 유지", if (state.wakeLockHeld) "활성" else "비활성")
                val gateFailed = state.wifi.status == BondLegProbeStatus.FAILED ||
                    state.cellular.status == BondLegProbeStatus.FAILED
                val gateText = when {
                    !running || !state.active -> "대기"
                    state.bothLegsReady -> "양쪽 최근 UDP/443 1,200B echo 성공"
                    gateFailed -> "실패"
                    else -> "검증 중"
                }
                Text(
                    text = "Gate: $gateText",
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        !running || !state.active -> MaterialTheme.colorScheme.onSurfaceVariant
                        state.bothLegsReady -> MaterialTheme.colorScheme.primary
                        gateFailed -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            Text(
                text = "이 카드는 두 물리 경로의 도달성만 검증합니다. QUIC 릴레이와 PC TUN 데이터 평면이 연결되기 전에는 기존 세션을 보존하는 본딩이 동작하지 않습니다.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

private fun bondLegSummary(state: BondLegProbeState): String {
    val status = when (state.status) {
        BondLegProbeStatus.STOPPED -> "중지"
        BondLegProbeStatus.DISABLED -> "비활성"
        BondLegProbeStatus.UNAVAILABLE -> "경로 없음"
        BondLegProbeStatus.PROBING -> if (state.validatedPayloadBytes != null) "READY 재확인 중" else "검증 중"
        BondLegProbeStatus.READY -> "READY"
        BondLegProbeStatus.FAILED -> "실패"
    }
    val details = buildList {
        state.rttMs?.let { add(String.format(Locale.US, "%.1fms", it)) }
        state.validatedPayloadBytes?.let { add("${it}B") }
        if (state.generation > 0L) add("gen=${state.generation}")
        state.error?.takeIf { it.isNotBlank() }?.let { add(it.replace('\n', ' ').take(64)) }
    }
    return if (details.isEmpty()) status else "$status (${details.joinToString()})"
}

/**
 * FSM 상태 카드 + AUTO/MANUAL 토글 (산출물 A §6·§11).
 * MANUAL 선택 시 경로(WiFi/셀) 지정 칩을 노출한다.
 */
@Composable
private fun FsmCard(
    fsm: FsmState?,
    running: Boolean,
    onSetMode: (NetworkPath?) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("전환 결정 (FSM)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            MonoRow("상태", fsm?.let { phaseLabel(it) } ?: "-")
            MonoRow("앱 의도 경로", fsm?.intendedPath?.let { pathLabel(it) } ?: "-")
            if (fsm?.activePath != fsm?.intendedPath) {
                MonoRow("마지막 성공 경로", fsm?.activePath?.let { pathLabel(it) } ?: "-")
            }
            if (fsm?.frozen == true) {
                MonoRow("F7", "동결 (양경로 동시 타임아웃 — 라디오 백스톱만)")
            }
            if (fsm != null && fsm.lockoutUntilMs > 0L) {
                MonoRow("lockout", "전환 실패 3회 → 잠금")
            }
            Spacer(Modifier.height(8.dp))
            // AUTO / MANUAL 토글 (§6.1). MANUAL 은 직교 플래그.
            val manual = fsm?.manual == true
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !manual,
                    onClick = { onSetMode(null) },
                    label = { Text("AUTO") },
                    enabled = running,
                )
                FilterChip(
                    selected = manual && fsm?.manualPath == NetworkPath.WIFI,
                    onClick = { onSetMode(NetworkPath.WIFI) },
                    label = { Text("MANUAL WiFi") },
                    enabled = running,
                )
                FilterChip(
                    selected = manual && fsm?.manualPath == NetworkPath.CELLULAR,
                    onClick = { onSetMode(NetworkPath.CELLULAR) },
                    label = { Text("MANUAL 셀") },
                    enabled = running,
                )
            }
        }
    }
}

/**
 * root·USB 테더링 경로 전환 제어 카드.
 *
 * - root 상태 배너: 미확보 시 "모니터 전용 모드"(F6) 경고.
 * - 실전환(root) 토글: 기본 OFF(dry-run). ON 시 tether 입력만 앱 정책 경로로 보낸다.
 * - 휴대폰의 Android 기본망과 Wi-Fi score는 정상 전환에서 변경하지 않는다.
 * - 원복 버튼: 앱 소유 capture/NAT/FORWARD를 제거해 stock 테더링으로 복귀한다.
 */
@Composable
private fun RootControlCard(
    running: Boolean,
    rootAvailable: Boolean,
    appliedPath: NetworkPath?,
    reapplyCount: Int,
    reapplyStorm: Boolean,
    realSwitchEnabled: Boolean,
    preferenceControlAvailable: Boolean,
    onSetRealSwitch: (Boolean) -> Unit,
    onTeardown: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("USB 테더링 경로 전환 (root)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))

            // root 상태 배너 (F6 모니터 전용).
            if (running && !rootAvailable) {
                Text(
                    text = "root(su) 미확보 — 모니터 전용 모드입니다. 감지·판정·로깅은 동작하나 실제 전환은 불가합니다 (F6).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            MonoRow("root", if (rootAvailable) "확보됨" else "없음")
            MonoRow("적용 경로", appliedPath?.let { pathLabel(it) } ?: "미적용 (기본 선택)")
            MonoRow("재적용", "$reapplyCount 회")
            if (!preferenceControlAvailable) {
                MonoRow("테더 경로 제어", "ip policy routing 미지원")
            }
            if (reapplyStorm) {
                Text(
                    text = "재적용 폭풍 감지 (분당 >10회) — WiFi 세션/OEM 동작 확인 필요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            Spacer(Modifier.height(8.dp))

            // 테더 경로 제어 활성화 토글 (기본 OFF=dry-run).
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "USB 테더 경로 제어 활성화",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = realSwitchEnabled,
                    onCheckedChange = { onSetRealSwitch(it) },
                    enabled = running && rootAvailable,
                )
            }
            Text(
                text = if (realSwitchEnabled) {
                    "휴대폰 기본망은 유지하고 PC의 USB 테더 트래픽만 선택 경로로 보냅니다. 경로별 외부 IP가 달라 기존 TCP 세션은 재수립될 수 있습니다."
                } else {
                    "dry-run — 결정만 로깅하고 실제 전환은 하지 않습니다."
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 2.dp),
            )

            Spacer(Modifier.height(8.dp))

            // 원복 버튼 — 앱 소유 tether capture 제거.
            OutlinedButton(
                onClick = onTeardown,
                enabled = running && rootAvailable,
            ) {
                Text("원복 (Android 기본 테더링)")
            }
        }
    }
}

/** 전환 로그 리스트 (산출물 A §11). 최신 우선(ViewModel 에서 뒤집음). */
@Composable
private fun DecisionLogCard(log: List<DecisionEvent>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("전환 로그", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            if (log.isEmpty()) {
                Text("(아직 결정 없음)", style = MaterialTheme.typography.bodySmall)
            } else {
                // 최근 20건만 표시(링버퍼는 200건 보관).
                log.take(20).forEach { e ->
                    val dry = if (e.dryRun) " [dryRun]" else ""
                    val trig = e.trigger?.let { " ${it.name}" } ?: ""
                    Text(
                        text = "${e.from}→${e.to}$trig  ${e.reason}$dry",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(vertical = 1.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PathCard(
    title: String,
    active: Boolean,
    available: Boolean,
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
                    text = buildString {
                        append(title)
                        if (active) append("  (앱 선택)")
                        if (!available) append("  (연결 없음)")
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "점수 ${quality?.score ?: "-"}",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Spacer(Modifier.height(8.dp))
            if (!available) {
                MonoRow("상태", "OS 네트워크 핸들 없음 — 과거 품질 숨김")
            } else {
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

private fun phaseLabel(s: FsmState): String {
    val base = when (s.phase) {
        dev.jsketi.adaptiverouting.domain.usecase.FsmPhase.INIT -> "INIT"
        dev.jsketi.adaptiverouting.domain.usecase.FsmPhase.WIFI_ACTIVE -> "WIFI_ACTIVE"
        dev.jsketi.adaptiverouting.domain.usecase.FsmPhase.CELL_ACTIVE -> "CELL_ACTIVE"
        dev.jsketi.adaptiverouting.domain.usecase.FsmPhase.SWITCHING -> "SWITCHING"
        dev.jsketi.adaptiverouting.domain.usecase.FsmPhase.SWITCH_FAILED -> "SWITCH_FAILED"
        dev.jsketi.adaptiverouting.domain.usecase.FsmPhase.NO_PATH -> "NO_PATH"
    }
    return if (s.manual) "$base · MANUAL(${s.manualPath?.let { pathLabel(it) } ?: "-"})" else "$base · AUTO"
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
