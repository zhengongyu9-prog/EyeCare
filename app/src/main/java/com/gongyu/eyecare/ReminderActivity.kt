package com.gongyu.eyecare

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class ReminderActivity : ComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: EyeCareStore
    private lateinit var countdownView: TextView
    private lateinit var titleView: TextView
    private lateinit var messageView: TextView
    private lateinit var exitButton: Button
    private var restId: String? = null
    private var preview = false
    private var previewEnd = 0L
    private var ended = false
    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (preview && ::countdownView.isInitialized && (key == "restId" || key == "sessionRevision")) {
            store.rest()?.let { adoptRest(it.id) }
        }
    }

    private val countdown = object : Runnable {
        override fun run() {
            if (ended) return
            val now = SystemClock.elapsedRealtime()
            val rest = if (preview) null else store.rest(now)
            if (!preview && rest?.id != restId) {
                // Another owner finished this rest. Never clear a newer session.
                store.logEvent("休息页关闭（该次休息已在其他入口结束）")
                ended = true
                finish()
                return
            }
            val remaining = if (preview) (previewEnd - now).coerceAtLeast(0L) else rest!!.remaining(now)
            val seconds = (remaining + 999L) / 1000L
            countdownView.text = "休息剩余 ${seconds / 60} 分 ${seconds % 60} 秒"
            if (remaining == 0L) endRest("倒计时结束") else handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = EyeCareStore(this)
        preview = intent.getBooleanExtra(EXTRA_PREVIEW, false)
        val entrySource = when {
            preview -> "App 内预览按钮"
            intent.action == ACTION_CONTINUE_REST -> "通知栏继续休息"
            intent.getStringExtra(EXTRA_ENTRY) == "auto_reminder" -> "到点自动提醒"
            intent.getStringExtra(EXTRA_ENTRY) == "notification_rest" -> "通知栏打开休息页"
            else -> "其他入口"
        }
        store.logEvent(if (savedInstanceState == null) "进入休息页（$entrySource）" else "休息页重建（$entrySource）")
        if (preview) {
            previewEnd = savedInstanceState?.getLong("previewEnd") ?: (SystemClock.elapsedRealtime() + EyeCareStore.REST_MILLIS)
        } else {
            restId = savedInstanceState?.getString(EXTRA_REST_ID)
                ?: if (intent.action == ACTION_CONTINUE_REST) store.startRestFromNotification()?.id
                else intent.getStringExtra(EXTRA_REST_ID)
            if (restId == null || store.beginRest(restId!!) == null) {
                store.logEvent("休息页未打开（休息任务无效或已结束）")
                finish()
                return
            }
            // Consume the manual-start action. Recreation must restore this same
            // rest, never interpret it as another request for 15 minutes.
            setIntent(Intent(intent).setAction(null).putExtra(EXTRA_REST_ID, restId))
            getSystemService(android.app.NotificationManager::class.java).cancel(9)
            EyeCareService.ensureRunning(this)
        }
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        enterImmersive()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(Color.rgb(247, 250, 247))
        }
        titleView = TextView(this).apply {
            text = if (preview) "休息页面预览" else "该休息一下了"
            textSize = 32f
            setTextColor(Color.rgb(30, 90, 55))
            gravity = Gravity.CENTER
        }
        messageView = TextView(this).apply {
            text = if (preview) "预览不会清零或暂停真实计时" else restMessage()
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 16)
        }
        countdownView = TextView(this).apply {
            textSize = 28f
            setTextColor(Color.rgb(30, 90, 55))
            gravity = Gravity.CENTER
        }
        exitButton = Button(this).apply {
            id = android.R.id.button1
            text = if (preview) "返回" else "紧急退出"
            setOnClickListener { endRest("紧急退出按钮") }
        }
        box.addView(titleView)
        box.addView(messageView)
        box.addView(countdownView)
        box.addView(exitButton)
        setContentView(box)
        store.prefs.registerOnSharedPreferenceChangeListener(preferencesListener)
        if (preview) store.rest()?.let { adoptRest(it.id) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (preview) {
                    endRest("返回键")
                } else {
                    store.logEvent("休息页按了返回键（真实休息不允许返回退出）")
                }
            }
        })
        handler.removeCallbacks(countdown)
        handler.post(countdown)
    }

    override fun onResume() {
        super.onResume()
        if (!preview && !isFinishing) EyeCareService.ensureRunning(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_PREVIEW, false)) return
        val incomingId = if (intent.action == ACTION_CONTINUE_REST) store.startRestFromNotification()?.id
            else intent.getStringExtra(EXTRA_REST_ID)
        if (incomingId == null) return
        if (!preview && incomingId == restId && !ended) return
        if (store.beginRest(incomingId) == null) return
        store.logEvent("休息页收到新的进入请求（通知栏或到点提醒）")
        setIntent(Intent(intent).setAction(null).putExtra(EXTRA_REST_ID, incomingId))
        adoptRest(incomingId)
    }

    private fun adoptRest(id: String) {
        // A real overlay also replaces a preview underneath it. Completing the
        // shared rest then closes both surfaces without leaving a second timer.
        handler.removeCallbacks(countdown)
        if (preview) store.logEvent("休息页从预览切换为真实休息提醒")
        preview = false
        restId = id
        ended = false
        titleView.text = "该休息一下了"
        messageView.text = restMessage()
        exitButton.text = "紧急退出"
        getSystemService(android.app.NotificationManager::class.java).cancel(9)
        EyeCareService.ensureRunning(this)
        handler.post(countdown)
    }

    private fun endRest(reason: String) {
        if (ended) return
        ended = true
        handler.removeCallbacks(countdown)
        if (!preview) {
            if (reason == "倒计时结束") store.logEvent("完成休息并退出（倒计时结束）")
            else store.logEvent("退出休息页（$reason，提前退出）")
            restId?.let { id ->
                store.finishRest(id)
                EyeCareService.ensureRunning(this, id)
            }
        } else {
            store.logEvent("退出休息页预览（$reason）")
        }
        finish()
    }

    private fun restMessage(): String = if (store.rest()?.preservedUsedMillis != null)
        "请放下手机休息\n提前退出会保留连续使用时间\n完成 15 分钟休息后开始下一轮计时"
        else "请放下手机休息\n15 分钟后自动结束并开始下一轮计时"

    private fun enterImmersive() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong("previewEnd", previewEnd)
        outState.putString(EXTRA_REST_ID, restId)
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    override fun onDestroy() {
        handler.removeCallbacks(countdown)
        if (::store.isInitialized) store.prefs.unregisterOnSharedPreferenceChangeListener(preferencesListener)
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONTINUE_REST = "com.gongyu.eyecare.CONTINUE_REST"
        const val EXTRA_REST_ID = "rest_id"
        const val EXTRA_PREVIEW = "preview"
        const val EXTRA_ENTRY = "entry_source"
    }
}
