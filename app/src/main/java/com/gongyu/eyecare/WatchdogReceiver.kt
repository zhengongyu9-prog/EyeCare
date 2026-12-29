package com.gongyu.eyecare

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.UserManager

/**
 * Receives AlarmManager wakeups instead of targeting startForegroundService()
 * directly, so blocked inexact alarms record diagnostics and post a recovery
 * notification instead of being dropped silently by ActivityManager.
 */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != EyeCareService.ACTION_TIMER_DEADLINE) return
        val userManager = context.getSystemService(UserManager::class.java)
        if (!userManager.isUserUnlocked) return

        val store = EyeCareStore(context)
        if (!store.enabled) return

        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EyeCare:WatchdogWake")
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(5_000L)
        try {
            val (started, error) = EyeCareService.ensureRunningWithError(
                context,
                actionOverride = EyeCareService.ACTION_TIMER_DEADLINE
            )
            if (!started) {
                store.logEvent("定时唤醒未能拉起计时服务：${error ?: "未知原因"}")
                EyeCareService.postRecoveryNotification(
                    context,
                    "后台计时已中断，点此恢复护眼提醒"
                )
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }
}
