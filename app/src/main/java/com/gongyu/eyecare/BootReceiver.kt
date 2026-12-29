package com.gongyu.eyecare

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.UserManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        // Credential-encrypted SharedPreferences are unavailable before unlock.
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return

        // Persist the event so a missing boot start can be distinguished from a
        // receiver that ran but failed to start the service.
        val store = EyeCareStore(context)
        store.recordLastExitInfo(context)
        store.recordBootEvent(action)
        val bootDelayMinutes = SystemClock.elapsedRealtime() / 60_000
        store.logEvent(
            when {
                action == Intent.ACTION_MY_PACKAGE_REPLACED -> "应用更新完成（MY_PACKAGE_REPLACED）"
                bootDelayMinutes >= 2 -> "收到开机广播（$action，开机后 $bootDelayMinutes 分钟），说明开机时 App 被系统停止了"
                else -> "收到开机广播（$action，开机后 $bootDelayMinutes 分钟，正常）"
            }
        )
        val (started, error) = EyeCareService.ensureRunningWithError(context)
        store.recordBootStart(started, error)
        store.logEvent(
            when {
                started -> "启动计时服务成功"
                !store.enabled -> "护眼模式已关闭，未启动计时"
                else -> "启动计时服务失败：${error ?: "未知原因"}"
            }
        )
        if (!started && store.enabled) {
            EyeCareService.postRecoveryNotification(
                context,
                "自启动被系统拦截，点此恢复护眼计时"
            )
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
