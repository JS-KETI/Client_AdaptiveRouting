package dev.jsketi.adaptiverouting.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 부팅 때 WiFi connected-score override와 구형 route/NAT 잔존물을 원복하는 fail-open 진입점. */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        RoutingForegroundService.restoreDefaultAfterBoot(context)
    }
}
