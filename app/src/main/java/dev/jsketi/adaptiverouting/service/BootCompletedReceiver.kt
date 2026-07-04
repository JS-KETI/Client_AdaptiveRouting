package dev.jsketi.adaptiverouting.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 산출물 A §9 — 부팅 완료 시 서비스 자동 시작(설정 기반). Phase 0에서는 선언만.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        // TODO(Phase 1+): 자동 시작 설정이 켜져 있으면 RoutingForegroundService.start(context)
    }
}
