package com.gongyu.eyecare

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Owns rest completion, session resets, and durable timer checkpoints. */
internal class EyeCareStore(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("eye", Context.MODE_PRIVATE)
    val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    val revision: Long get() = prefs.getLong("sessionRevision", 0L)
    val enabled: Boolean get() = prefs.getBoolean("enabled", true)
    val pauseUntil: Long get() = prefs.getLong("pauseUntil", 0L)
    val minutes: Int get() = prefs.getInt("minutes", 30).coerceIn(5, 60)

    data class Rest(val id: String, val endElapsed: Long, val preservedUsedMillis: Long? = null) {
        fun remaining(now: Long) = (endElapsed - now).coerceAtLeast(0L)
    }

    fun rest(now: Long = SystemClock.elapsedRealtime()): Rest? {
        val wallEnd = prefs.getLong("restUntil", 0L)
        if (wallEnd == 0L) return null
        val id = prefs.getString("restId", null) ?: "legacy-$wallEnd"
        val end = if (prefs.getInt("restBoot", -2) == bootCount) {
            prefs.getLong("restEndElapsed", now)
        } else {
            now + (wallEnd - System.currentTimeMillis()).coerceIn(0L, REST_MILLIS)
        }
        val preservedUsage = if (prefs.getBoolean("restPreservesUsage", false))
            prefs.getLong("restSavedUsedMillis", 0L) else null
        return Rest(id, end, preservedUsage)
    }

    fun beginRest(requestId: String, preservedUsedMillis: Long? = null): Rest? {
        rest()?.let { return it.takeIf { current -> current.id == requestId } }
        // An old notification/restored Activity must never resurrect a finished rest.
        if (prefs.getString("pendingReminderId", null) != requestId) return null
        val now = SystemClock.elapsedRealtime()
        prefs.edit {
            putString("restId", requestId)
            putLong("restUntil", System.currentTimeMillis() + REST_MILLIS)
            putLong("restEndElapsed", now + REST_MILLIS)
            putInt("restBoot", bootCount)
            putBoolean("restPreservesUsage", preservedUsedMillis != null)
            if (preservedUsedMillis != null) putLong("restSavedUsedMillis", preservedUsedMillis)
            else remove("restSavedUsedMillis")
            remove("pendingReminderId")
            if (preservedUsedMillis != null) restorePreservedUsage(preservedUsedMillis, now)
            else resetUsage()
        }
        return Rest(requestId, now + REST_MILLIS, preservedUsedMillis)
    }

    fun startRestFromNotification(): Rest? {
        // A stale notification must respect the user's current pause/off choice.
        if (!enabled || pauseUntil > System.currentTimeMillis()) return null
        rest()?.let { current ->
            if (current.remaining(SystemClock.elapsedRealtime()) > 0L) return current
            finishRest(current.id)
        }
        val now = SystemClock.elapsedRealtime()
        val snapshot = restoreTimer(now)
        val sinceCheckpoint = now - prefs.getLong("timerCheckpoint", now)
        // Include the sub-second interval since the last live service tick, but
        // never treat a long unobserved service outage as screen-use time.
        val recentUse = if (snapshot != null && prefs.getString("timerStatus", "") == "counting" &&
            sinceCheckpoint in 0L..2_000L) sinceCheckpoint else 0L
        return beginRest(pendingReminderId(), (snapshot?.usedMillis ?: 0L) + recentUse)
    }

    fun finishRest(expectedId: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        val current = rest(now)?.takeIf { it.id == expectedId } ?: return false
        val resumeUsage = current.preservedUsedMillis?.takeIf { current.remaining(now) > 0L }
        prefs.edit {
            clearRest()
            putString("lastFinishedRestId", expectedId)
            if (resumeUsage != null) restorePreservedUsage(resumeUsage, now)
            else resetUsage()
        }
        return true
    }

    fun pendingReminderId(): String {
        prefs.getString("pendingReminderId", null)?.let { return it }
        return UUID.randomUUID().toString().also { id -> prefs.edit { putString("pendingReminderId", id) } }
    }

    fun recordBootEvent(action: String) {
        prefs.edit {
            putLong("bootEventAt", System.currentTimeMillis())
            putString("bootEventAction", action)
            putInt("bootEventBootCount", bootCount)
            putBoolean("bootEventEnabled", enabled)
            remove("bootStartResult")
            remove("bootStartError")
        }
    }

    fun recordBootStart(started: Boolean, error: String? = null) {
        prefs.edit {
            putBoolean("bootStartResult", started)
            putLong("bootStartAt", System.currentTimeMillis())
            if (error == null) remove("bootStartError") else putString("bootStartError", error)
        }
    }

    fun recordServiceStartError(error: Throwable) {
        prefs.edit {
            putString("lastStartError", "${error.javaClass.simpleName}: ${error.message}")
            putLong("lastStartErrorAt", System.currentTimeMillis())
        }
    }

    fun recordLastExitInfo(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val manager = context.getSystemService(ActivityManager::class.java) ?: return
        val latest = try {
            manager.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                .filter { it.reason != ApplicationExitInfo.REASON_PACKAGE_UPDATED }
                .maxByOrNull { it.timestamp }
        } catch (_: RuntimeException) {
            null
        } ?: return

        val description = latest.description.orEmpty()
        val lastLoggedAt = prefs.getLong("lastLoggedExitTimestamp", 0L)
        if (latest.timestamp <= lastLoggedAt) return

        val isForceStop = latest.reason == ApplicationExitInfo.REASON_USER_REQUESTED &&
            (description.contains("LockScreenClean", ignoreCase = true) ||
                description.contains("force", ignoreCase = true) ||
                description.contains("stop ", ignoreCase = true))

        prefs.edit {
            putLong("lastLoggedExitTimestamp", latest.timestamp)
            putInt("lastExitReason", latest.reason)
            putString("lastExitDescription", description)
            putBoolean("lastExitWasForceStop", isForceStop)
        }
        val stamp = formatTime(latest.timestamp)
        val detail = if (description.isNotBlank()) description else reasonLabel(latest.reason)
        logEvent(
            if (isForceStop) {
                "上次退出（$stamp）被系统强行停止：$detail（会导致开机自启动和后台闹钟被屏蔽）"
            } else {
                "上次退出（$stamp）：$detail"
            }
        )
    }

    fun forceStopWarning(): Pair<Long, String>? {
        if (!prefs.getBoolean("lastExitWasForceStop", false)) return null
        val timestamp = prefs.getLong("lastLoggedExitTimestamp", 0L)
        if (timestamp <= 0L || timestamp == prefs.getLong("dismissedExitTimestamp", 0L)) return null
        val description = prefs.getString("lastExitDescription", "").orEmpty()
        val detail = description.ifBlank { "系统强行停止" }
        return timestamp to "上次退出（${formatTime(timestamp)}）被系统强行停止：$detail"
    }

    fun dismissForceStopWarning(timestamp: Long) {
        prefs.edit { putLong("dismissedExitTimestamp", timestamp) }
    }

    fun diagnosticSummary(): String {
        val parts = mutableListOf<String>()
        val bootAt = prefs.getLong("bootEventAt", 0L)
        if (bootAt > 0L) {
            val action = prefs.getString("bootEventAction", "").orEmpty().substringAfterLast('.')
            val result = if (prefs.contains("bootStartResult")) {
                if (prefs.getBoolean("bootStartResult", false)) "启动成功"
                else "启动失败"
            } else "未完成"
            val bootErr = prefs.getString("bootStartError", null)?.let { "（$it）" }.orEmpty()
            parts += "最近广播：${formatTime(bootAt)} $action → $result$bootErr"
        } else {
            parts += "最近广播：暂无记录"
        }
        val errAt = prefs.getLong("lastStartErrorAt", 0L)
        val err = prefs.getString("lastStartError", null)
        if (errAt > 0L && !err.isNullOrBlank()) {
            parts += "最近启动错误：${formatTime(errAt)} $err"
        }
        val exitAt = prefs.getLong("lastLoggedExitTimestamp", 0L)
        if (exitAt > 0L) {
            val desc = prefs.getString("lastExitDescription", "").orEmpty()
                .ifBlank { reasonLabel(prefs.getInt("lastExitReason", -1)) }
            parts += "上次进程退出：${formatTime(exitAt)} $desc"
        }
        return parts.joinToString("\n")
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(millis))

    private fun reasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "内存回收（LOW_MEMORY）"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "用户或系统请求停止"
        ApplicationExitInfo.REASON_SIGNALED -> "进程信号终止"
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "应用崩溃"
        ApplicationExitInfo.REASON_ANR -> "无响应（ANR）"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "应用更新"
        ApplicationExitInfo.REASON_OTHER -> "其他系统回收"
        else -> "原因码 $reason"
    }

    fun logEvent(message: String) {
        val stamp = formatTime(System.currentTimeMillis())
        synchronized(EyeCareStore::class.java) {
            val previous = prefs.getString("eventLog", "").orEmpty()
                .lineSequence().filter { it.isNotBlank() }.take(99).toList()
            val updated = (listOf("$stamp  $message") + previous).joinToString("\n")
            prefs.edit { putString("eventLog", updated) }
        }
    }

    fun eventLog(): String = prefs.getString("eventLog", "").orEmpty()

    fun clearEventLog() {
        prefs.edit { remove("eventLog") }
    }

    fun setEnabled(value: Boolean) {
        prefs.edit {
            putBoolean("enabled", value)
            putString("timerStatus", if (value) "starting" else "disabled")
            remove("pauseUntil")
            remove("pauseLabel")
            clearRest()
            resetUsage()
        }
    }

    fun pause(label: String, until: Long) {
        prefs.edit {
            putBoolean("enabled", true)
            putString("pauseLabel", label)
            putLong("pauseUntil", until)
            clearRest()
            resetUsage()
        }
    }

    fun cancelPause() {
        if (pauseUntil == 0L && enabled) return
        prefs.edit {
            putBoolean("enabled", true)
            remove("pauseUntil")
            remove("pauseLabel")
            resetUsage()
        }
    }

    fun restoreTimer(now: Long): UsageTimer.Snapshot? {
        if (prefs.getInt("timerBoot", -2) != bootCount ||
            prefs.getLong("timerRevision", -1L) != revision ||
            prefs.getLong("timerCheckpoint", Long.MAX_VALUE) > now) return null
        return UsageTimer.Snapshot(
            prefs.getLong("usedMillis", 0L),
            prefs.getLong("inactiveSinceElapsed", -1L).takeIf { it >= 0L }
        )
    }

    fun saveTimer(timer: UsageTimer, now: Long, status: String) {
        val snapshot = timer.snapshot(now)
        prefs.edit {
            putLong("usedMillis", snapshot.usedMillis)
            putLong("usedSeconds", snapshot.usedMillis / 1000L)
            putLong("inactiveSinceElapsed", snapshot.inactiveSince ?: -1L)
            putLong("timerCheckpoint", now)
            putInt("timerBoot", bootCount)
            putLong("timerRevision", revision)
            putLong("serviceHeartbeat", System.currentTimeMillis())
            putString("timerStatus", status)
        }
    }

    private fun SharedPreferences.Editor.clearRest() {
        remove("restId")
        remove("restUntil")
        remove("restEndElapsed")
        remove("restBoot")
        remove("restPreservesUsage")
        remove("restSavedUsedMillis")
        remove("pendingReminderId")
    }

    private fun SharedPreferences.Editor.restorePreservedUsage(usedMillis: Long, now: Long) {
        val nextRevision = revision + 1L
        putLong("sessionRevision", nextRevision)
        putLong("usedMillis", usedMillis)
        putLong("usedSeconds", usedMillis / 1_000L)
        putLong("inactiveSinceElapsed", -1L)
        putLong("timerCheckpoint", now)
        putInt("timerBoot", bootCount)
        putLong("timerRevision", nextRevision)
        remove("pendingReminderId")
    }

    private fun SharedPreferences.Editor.resetUsage() {
        putLong("sessionRevision", revision + 1L)
        putLong("usedMillis", 0L)
        putLong("usedSeconds", 0L)
        remove("timerRevision")
        remove("pendingReminderId")
    }

    companion object {
        const val REST_MILLIS = 15 * 60_000L
    }
}
