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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.jsketi.adaptiverouting.service.RoutingForegroundService
import dev.jsketi.adaptiverouting.ui.theme.AdaptiveRoutingTheme
import dev.jsketi.adaptiverouting.vm.MainViewModel

class MainActivity : ComponentActivity() {

    // Android 13+ POST_NOTIFICATIONS 런타임 요청
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 결과 무시 — 알림은 부가 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        maybeRequestNotificationPermission()
        setContent {
            AdaptiveRoutingTheme {
                val vm: MainViewModel = viewModel()
                val running by vm.serviceRunning.collectAsState()
                Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                    MainScreen(
                        running = running,
                        onStart = {
                            RoutingForegroundService.start(this)
                            vm.onServiceStarted()
                        },
                        onStop = {
                            RoutingForegroundService.stop(this)
                            vm.onServiceStopped()
                        },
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
}

@Composable
private fun MainScreen(
    running: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = if (running) "서비스 실행 중" else "서비스 중지됨",
            style = MaterialTheme.typography.headlineSmall,
        )
        Column(Modifier.padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Button(onClick = onStart, enabled = !running) { Text("서비스 시작") }
            Button(onClick = onStop, enabled = running, modifier = Modifier.padding(top = 8.dp)) {
                Text("서비스 중지")
            }
        }
    }
}
