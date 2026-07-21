package dev.jsketi.adaptiverouting.data.bonding

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Supplies the Phase 0 probe cadence with the current screen-interactive state. */
class DeviceInteractiveMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val powerManager = requireNotNull(appContext.getSystemService(PowerManager::class.java))
    private val _interactive = MutableStateFlow(powerManager.isInteractive)
    val interactive: StateFlow<Boolean> = _interactive.asStateFlow()

    private var started = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            _interactive.value = powerManager.isInteractive
        }
    }

    @Synchronized
    fun start() {
        check(!started) { "DeviceInteractiveMonitor already started" }
        _interactive.value = powerManager.isInteractive
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        started = true
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        runCatching { appContext.unregisterReceiver(receiver) }
    }
}
