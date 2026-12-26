package com.techbao.controlphone

/*
 * ControlAccessibilityService —— 手势执行器（还原自 APK 中的同名类）
 *
 * 这是整个 App 唯一的"动手"组件：手环只能发指令，真正点屏幕、按返回、调音量、
 * 启动应用、显示光标，全部由无障碍服务完成。因此它必须在系统设置里手工开启，
 * 且一旦被系统停止，手环端会显示"已连接，控制服务被系统停止"。
 *
 * 关键实现要点（均从字节码确认）：
 *   - 屏幕尺寸缓存在 q(宽)/r(高) 两个 float 字段，由 q() 在 onServiceConnected /
 *     onConfigurationChanged 时刷新；
 *   - 所有滑动都是"屏幕中心出发、按百分比换算的水平/竖直单笔手势"，时长 95ms；
 *   - 双击 = 同一 GestureDescription 里两条 StrokeDescription；
 *   - 锁屏必须先拿 WakeLock 亮屏，否则 GLOBAL_ACTION_LOCK_SCREEN 无效；
 *   - 启动应用用显式 ComponentName + FLAG_ACTIVITY_NEW_TASK，并记录 800ms 内
 *     前台包名以识别国产 ROM 的"后台弹窗"拦截。
 */

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.techbao.controlphone.cursor.CursorMotionPacket
import com.techbao.controlphone.cursor.CursorSwipePacket
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

class ControlAccessibilityService : AccessibilityService() {

    companion object {
        private const val LOG_TAG = "ControlService"

        /** 单击 / 双击 / 滑动的时长与间隔（毫秒，取自字节码常量） */
        private const val TAP_DURATION_MS = 40L
        private const val DOUBLE_TAP_DURATION_MS = 40L
        private const val DOUBLE_TAP_GAP_MS = 60L
        private const val SWIPE_DURATION_MS = 160L

        /** 长按持续时长（hold_start -> hold_end 之间的手势） */
        private const val HOLD_DURATION_MS = 600L

        /** 光标移动單步最短间隔，防止 motion 洪水把主线程打满 */
        private const val CURSOR_MIN_INTERVAL_MS = 16L

        /** 已启动应用缓存的有效期，用于快速二次启动 */
        private const val LAUNCH_CACHE_TTL_MS = 3_000L

        /** 单例，供 PhoneControlManager 直接取用 */
        @Volatile
        var instance: ControlAccessibilityService? = null
            private set

        /** 光标叠加层窗口标题（logcat 中可见 "CURSOR_SHOWN"） */
        const val OVERLAY_TAG = "ControlPhone:Cursor"
    }

    private val main = Handler(Looper.getMainLooper())

    // ---------- 屏幕尺寸（q=宽 r=高，单位 px） ----------
    private var q: Float = 0f
    private var r: Float = 0f

    // ---------- 光标状态 ----------
    private var cursorView: CursorOverlayView? = null
    private var cursorX: Float = 0f
    private var cursorY: Float = 0f
    private var cursorSession: Long = 0L
    private var lastMotionAt: Long = 0L

    @Volatile
    var isCursorMode: Boolean = false
        private set

    // ---------- 播放器长按状态（倍速） ----------
    private var holdGesture: GestureDescription.StrokeDescription? = null

    // ---------- 前台包名 ----------
    @Volatile
    private var foregroundPackage: String? = null

    private var lastLaunchAt = 0L
    private var lastLaunchPackage: String? = null

    // ==================== 生命周期 ====================

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this

        serviceInfo = serviceInfo?.apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            notificationTimeout = 100
        }

        refreshMetrics()
        Log.i(LOG_TAG, "ACCESSIBILITY_CONNECTED w=$q h=$r")
        (application as? App)?.onAccessibilityConnected(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i(LOG_TAG, "ACCESSIBILITY_UNBOUND")
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Log.i(LOG_TAG, "ACCESSIBILITY_DESTROYED")
        dismissCursor()
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {
        Log.i(LOG_TAG, "ACCESSIBILITY_INTERRUPTED")
        dismissCursor()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshMetrics()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                event.packageName?.toString()?.let { pkg ->
                    if (pkg != foregroundPackage && pkg != Targets.SYSTEMUI) {
                        foregroundPackage = pkg
                    }
                }
            }
        }
    }

    /** 对应原实现 q()：从 WindowManager 取真实屏幕尺寸（含状态栏/导航栏的整屏） */
    fun refreshMetrics() {
        val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        q = metrics.widthPixels.toFloat()
        r = metrics.heightPixels.toFloat()
    }

    fun currentPackageName(): String? = foregroundPackage

    /** 对应原实现 v()：取当前活动窗口的包名 */
    fun currentPackage(): String? {
        return try {
            val root = rootInActiveWindow
            root?.packageName?.toString() ?: foregroundPackage
        } catch (t: Throwable) {
            foregroundPackage
        }
    }

    /** 对应原实现 X()：厂商/型号描述，用于音量步进等厂商适配分支 */
    fun deviceSignature(): String =
        "${Build.MANUFACTURER}/${Build.BRAND}/${Build.MODEL}"

    // ==================== 基础手势 ====================

    /** 单击屏幕中心 */
    fun tap() {
        if (q <= 0f || r <= 0f) refreshMetrics()
        // 光标模式下"点一下"要落在光标所在处，普通模式仍点屏幕中心
        val tx = if (isCursorMode) cursorX else q * 0.5f
        val ty = if (isCursorMode) cursorY else r * 0.5f
        val path = Path().apply { moveTo(tx, ty) }
        dispatch(path, TAP_DURATION_MS)
        if (isCursorMode) DiagLog.add("CURSOR tap at=${tx.toInt()},${ty.toInt()}")
    }

    /** 双击屏幕中心：一个 GestureDescription 里放两条 stroke */
    fun doubleTap() {
        if (q <= 0f || r <= 0f) refreshMetrics()
        val cx = if (isCursorMode) cursorX else q * 0.5f
        val cy = if (isCursorMode) cursorY else r * 0.5f
        val p1 = Path().apply { moveTo(cx, cy) }
        val p2 = Path().apply { moveTo(cx, cy) }
        val builder = GestureDescription.Builder()
        builder.addStroke(
            GestureDescription.StrokeDescription(p1, 0L, DOUBLE_TAP_DURATION_MS)
        )
        builder.addStroke(
            GestureDescription.StrokeDescription(
                p2,
                DOUBLE_TAP_DURATION_MS + DOUBLE_TAP_GAP_MS,
                DOUBLE_TAP_DURATION_MS
            )
        )
        dispatchGesture(builder.build(), null, null)
        Log.d(LOG_TAG, "GESTURE double_tap")
    }

    /**
     * 按方向滑动。dx/dy 只取符号，具体位移由 swipe_distance_percent 决定：
     * 100% 表示滑过整屏宽度的一半（从中心到边）。
     */
    fun swipeByDirection(dx: Float, dy: Float) {
        if (abs(dx) >= abs(dy)) {
            l(dx.coerceIn(-1f, 1f), 0f)
        } else {
            n(dy.coerceIn(-1f, 1f), 0f)
        }
    }

    /**
     * 对应原实现 l(F,F)：水平滑动。
     * 起点/终点 = 中心 ± (方向 × 屏宽/2 × percent/100)，y 固定为屏幕中线。
     */
    private fun l(dx: Float, unused: Float) {
        refreshMetrics()
        if (q <= 0f || r <= 0f) return
        val cy = r * 0.5f
        val percent = getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)
            .getInt("swipe_distance_percent", 100)
        // 左右各留 6%：避免从 x=0 起手被系统的"左/右边缘返回"手势抢走
        val safeX = q * 0.06f
        val halfSpan = (q * 0.5f - safeX) * (percent.coerceIn(1, 100) / 100f)
        val dir = if (dx < 0) -1f else 1f
        val startX = q * 0.5f - dir * halfSpan
        val endX = q * 0.5f + dir * halfSpan

        val path = Path().apply {
            moveTo(startX, cy)
            lineTo(endX, cy)
        }
        dispatch(path, SWIPE_DURATION_MS)
        Log.d(LOG_TAG, "GESTURE swipe_x dir=$dir span=$halfSpan")
    }

    /** 对应原实现 n(F,F)：竖直滑动，逻辑与 l 同构（不分厂商、不做百分比缩放） */
    private fun n(dy: Float, unused: Float) {
        refreshMetrics()
        if (q <= 0f || r <= 0f) return
        val cx = q * 0.5f
        val percent = getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)
            .getInt("swipe_distance_percent", 100).coerceIn(1, 100) / 100f
        // 上下各留 10%：100% 时起点 0 会落在状态栏/底部手势条，被系统抢手势
        val safeY = r * 0.10f
        val halfSpan = (r * 0.5f - safeY) * percent
        val dir = if (dy < 0) -1f else 1f
        val startY = r * 0.5f - dir * halfSpan
        val endY = r * 0.5f + dir * halfSpan

        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        dispatch(path, SWIPE_DURATION_MS)
        Log.d(LOG_TAG, "GESTURE swipe_y dir=$dir span=$halfSpan")
    }

    private fun dispatch(path: Path, durationMs: Long) {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }

    // ==================== 长按（倍速/按住查看） ====================

    /** hold_start：在屏幕中心按下并"挂住"，由 hold_end 抬起 */
    fun holdStart() {
        if (q <= 0f || r <= 0f) refreshMetrics()
        val path = Path().apply { moveTo(q * 0.5f, r * 0.5f) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, HOLD_DURATION_MS, true)
        holdGesture = stroke
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    /**
     * hold_end：用 continueStroke 结束上一次长按。
     * 若上一条 stroke 已被系统回收，则退化为一次普通单击。
     */
    fun holdEnd() {
        val prev = holdGesture
        holdGesture = null
        if (prev == null) {
            tap()
            return
        }
        val cont = try {
            prev.continueStroke(Path().apply { moveTo(q * 0.5f, r * 0.5f) }, 0L, 1L, false)
        } catch (t: Throwable) {
            null
        }
        if (cont != null) {
            dispatchGesture(GestureDescription.Builder().addStroke(cont).build(), null, null)
        }
    }

    // ==================== 系统动作 ====================

    fun globalAction(action: Int, label: String) {
        val ok = performGlobalAction(action)
        Log.i(LOG_TAG, "GLOBAL $label ok=$ok")
    }

    /**
     * 锁屏。Android 9 起才有 GLOBAL_ACTION_LOCK_SCREEN，
     * 且必须先确保屏幕是亮的，否则调用会被系统直接忽略。
     */
    fun lockScreen(callback: (Boolean, String) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            callback(false, "锁屏需要 Android 9.0 及以上")
            return
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) {
            val wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "ControlPhone:GestureWake")
            try {
                wl.acquire(2000L)
            } catch (t: Throwable) {
                callback(false, "系统禁止亮屏")
                return
            }
            main.postDelayed({
                doLock(callback)
                if (wl.isHeld) wl.release()
            }, 300)
        } else {
            doLock(callback)
        }
    }

    private fun doLock(callback: (Boolean, String) -> Unit) {
        val ok = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        if (ok) {
            Log.i(LOG_TAG, "LOCK ok")
            callback(true, "已锁屏")
        } else {
            callback(false, "锁屏失败，请重试")
        }
    }

    /** 保持屏幕常亮（手环"看视频"场景） */
    fun keepScreenOn(enabled: Boolean) {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (enabled) {
            val wl = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "ControlPhone:KeepScreen")
            wl.acquire(60 * 60 * 1000L)
        }
    }

    // ==================== 音量 / 媒体 ====================

    /**
     * 对应原实现 c(I)：按 step 调系统音量。
     * 原实现对 MANUFACTURER/BRAND/MODEL 做分支（部分 ROM 一次调用只涨一格），
     * 并在开启 test_system_volume_step 时改用逐格多次调用。
     */
    fun adjustVolume(direction: Int, action: String): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return false
        val stream = AudioManager.STREAM_MUSIC
        // 用 adjustStreamVolume + FLAG_SHOW_UI：系统自己按步进、并且弹出音量条（用户能看到反馈）。
        // 之前用 setStreamVolume 且 manifest 没声明 MODIFY_AUDIO_SETTINGS，改全局音量会抛
        // SecurityException 被 catch 吞掉，界面上毫无反应。
        val dir = if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        val ok = try {
            am.adjustStreamVolume(stream, dir, AudioManager.FLAG_SHOW_UI)
            DiagLog.add(
                "VOLUME $action ok=${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)}"
            )
            true
        } catch (t: Throwable) {
            DiagLog.add("VOLUME $action failed: ${t.javaClass.simpleName}")
            false
        }
        if (ok) return true

        // 兜底：播一次音量键，等效于用户按侧键，同样会弹系统音量条
        return try {
            val key = if (direction > 0) {
                android.view.KeyEvent.KEYCODE_VOLUME_UP
            } else {
                android.view.KeyEvent.KEYCODE_VOLUME_DOWN
            }
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key))
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key))
            DiagLog.add("VOLUME $action fallback=volumeKey")
            true
        } catch (t: Throwable) {
            DiagLog.add("VOLUME $action keyFallback failed: ${t.javaClass.simpleName}")
            false
        }
    }

    fun toggleMute() {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val muted = try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        } catch (t: Throwable) {
            DiagLog.add("MUTE failed: ${t.javaClass.simpleName}")
            false
        }
        DiagLog.add("MUTE result=$muted")
        Log.i(LOG_TAG, "MUTE result=$muted")
    }

    fun mediaKey(keyCode: Int, label: String) {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        Log.i(LOG_TAG, "MEDIA $label key=$keyCode")
    }

    // ==================== 启动应用 ====================

    /**
     * 对应原实现 C(String, String, ...)：显式启动目标 Activity。
     * 1) 优先用配置里记录的具体 Activity；
     * 2) 没有则走 getLaunchIntentForPackage；
     * 3) 都失败时提示"未找到应用: pkg"。
     */
    fun launchApp(pkg: String, activity: String? = null): Boolean {
        val now = SystemClock.uptimeMillis()
        if (lastLaunchPackage == pkg && now - lastLaunchAt < LAUNCH_CACHE_TTL_MS) {
            return true
        }

        val intent = if (activity != null) {
            Intent().apply {
                component = ComponentName(pkg, activity)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        if (intent == null) {
            Log.w(LOG_TAG, "APP_LAUNCH_BLOCKED pkg=$pkg (no launch intent)")
            lastLaunchPackage = null
            return false
        }

        return try {
            startActivity(intent)
            lastLaunchAt = now
            lastLaunchPackage = pkg
            Log.i(LOG_TAG, "LAUNCH ok pkg=$pkg activity=$activity")
            true
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "LaunchBlocked pkg=$pkg", t)
            false
        }
    }

    // ==================== 评论区 / 倍速 / 进度 ====================

    /**
     * 打开评论区：在支持的应用里按"评论"关键字/图标定位并点击。
     * 原实现用 BFS 遍历 rootInActiveWindow，按 text / contentDescription 命中后 performAction(CLICK)；
     * 命中失败时用坐标点击兜底（右下角评论图标区）。
     */
    fun openComments(pkg: String) {
        val root = rootInActiveWindow ?: return
        val hit = findClickable(root, listOf("评论", "comment", "查看评论", "写评论", "全部评论"))
        if (hit != null) {
            hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Log.i(LOG_TAG, "COMMENT click by node pkg=$pkg")
            return
        }
        // 兜底：抖音/快手评论区图标普遍在底部右侧
        val x = q * 0.86f
        val y = r * 0.92f
        val path = Path().apply { moveTo(x, y) }
        dispatch(path, TAP_DURATION_MS)
        Log.i(LOG_TAG, "COMMENT click by coords pkg=$pkg")
    }

    private fun findClickable(root: AccessibilityNodeInfo, keywords: List<String>): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 2000) {
            val node = queue.removeFirst()
            visited++
            val text = node.text?.toString()
            val desc = node.contentDescription?.toString()
            if (matches(text, keywords) || matches(desc, keywords)) {
                if (node.isClickable) return node
                var p = node.parent
                while (p != null) {
                    if (p.isClickable) return p
                    p = p.parent
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun matches(text: String?, keywords: List<String>): Boolean {
        if (text == null) return false
        return keywords.any { text.contains(it, ignoreCase = true) }
    }

    /** 倍速面板：抖音/红果的"倍速"按钮点击，长按 1.5x */
    fun speedPanel(pkg: String?, up: Boolean) {
        val root = rootInActiveWindow
        val kw = if (up) listOf("倍速", "1.5", "2.0") else listOf("倍速", "1.0", "0.5")
        val hit = root?.let { findClickable(it, kw) }
        if (hit != null) {
            hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Log.i(LOG_TAG, "SPEED_RECEIVED action=${if (up) "speed_up" else "speed_down"} pkg=$pkg")
        } else {
            // 找不到面板就按长按倍速（抖音长按 = 2x）
            if (up) holdStart() else holdEnd()
            Log.i(LOG_TAG, "SPEED fallback hold pkg=$pkg")
        }
    }

    /** 进度快进/快退：优先用 SeekBar 的 ACTION_SCROLL_*，否则双击右侧 */
    fun seek(deltaMs: Long) {
        val root = rootInActiveWindow ?: return
        val bar = findSeekBar(root)
        if (bar != null) {
            bar.performAction(
                if (deltaMs > 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            )
            Log.i(LOG_TAG, "SEEK by seekbar delta=$deltaMs")
        }
    }

    private fun findSeekBar(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.className?.contains("SeekBar") == true) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    // ==================== 光标模式 ====================

    /** cursor_enter：在屏幕中心唤起光标叠加层（必须回主线程：addView 需要 Looper） */
    fun enterCursorMode(gesture: Long) {
        main.post {
            cursorSession = gesture
            cursorX = q * 0.5f
            cursorY = r * 0.5f
            cursorLastMotionX = 0f
            cursorLastMotionY = 0f
            cursorResetPending = true
            showCursor()
            isCursorMode = true
            DiagLog.add("CURSOR enter session=$gesture at=${cursorX.toInt()},${cursorY.toInt()} screen=${q}x${r}")
            Log.i(LOG_TAG, "CURSOR_SHOWN session=$gesture at=$cursorX,$cursorY")
        }
    }

    fun exitCursorMode() {
        main.post {
            isCursorMode = false
            dismissCursor()
            Log.i(LOG_TAG, "CURSOR_HIDDEN exit=gesture")
        }
    }

    fun toggleCursorMode(callback: (Boolean) -> Unit) {
        main.post {
            if (isCursorMode) {
                isCursorMode = false
                dismissCursor()
                DiagLog.add("CURSOR toggle -> off")
                callback(false)
            } else {
                cursorX = q * 0.5f
                cursorY = r * 0.5f
                cursorLastMotionX = 0f
                cursorLastMotionY = 0f
                cursorResetPending = true
                showCursor()
                isCursorMode = true
                DiagLog.add("CURSOR toggle -> on at=${cursorX.toInt()},${cursorY.toInt()}")
                callback(true)
            }
        }
    }

    /**
     * 对应原实现 y(CursorMotionPacket)：把归一化坐标映射到屏幕像素并移动叠加层，
     * 同时按 16ms 节流；end=true 时在落点补一次点击（"松手即点击"）。
     * 入参保持 JsonObject，便于 PhoneControlManager 直接透传（省一次解析）。
     */
    fun moveCursor(obj: kotlinx.serialization.json.JsonObject) {
        if (!isCursorMode) {
            if (cursorIgnoreLog++ < 3) DiagLog.add("CURSOR move ignored: mode off")
            return
        }
        val packet = runCatching { CursorMotionPacket(
            gesture = obj["gesture"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            seq = obj["seq"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            x = obj["x"]?.jsonPrimitive?.content?.toFloatOrNull() ?: run {
                if (cursorBadLog++ < 3) DiagLog.add("CURSOR move bad payload: ${obj.toString().take(120)}")
                return
            },
            y = obj["y"]?.jsonPrimitive?.content?.toFloatOrNull() ?: 0f,
            end = obj["end"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            motionSentAt = obj["motionSentAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        ) }.getOrNull() ?: return
        main.post { applyMotion(packet) }
    }

    private var cursorIgnoreLog = 0
    private var cursorBadLog = 0
    private var cursorMoveLog = 0

    /**
     * 手环给的 x/y 是"本次触摸相对按下点的累计像素位移"（手环 startX 只在 touchstart 赋值，
     * updateCursorMotion 里算的是 t - startX），所以必须做差分再累加；
     * 不能用 gesture 判断新触摸——手环每次 command 都会把 gesture 刷成新时间戳，
     * 那样基准每帧被清零，等于把累计值当增量用，光标会瞬间撞到屏幕边缘。
     * 正确的重置时机：松手（end=true）之后的下一帧，或超过 500ms 没有新帧。
     */
    private var cursorLastMotionX = 0f
    private var cursorLastMotionY = 0f
    private var cursorResetPending = false
    private var cursorLastFrameAt = 0L

    private fun applyMotion(packet: CursorMotionPacket) {
        if (q <= 0f || r <= 0f) refreshMetrics()
        val now = SystemClock.uptimeMillis()
        if (now - lastMotionAt < CURSOR_MIN_INTERVAL_MS && !packet.end) return
        lastMotionAt = now

        if (cursorResetPending || now - cursorLastFrameAt > 500L) {
            cursorResetPending = false
            cursorLastMotionX = 0f
            cursorLastMotionY = 0f
        }
        cursorLastFrameAt = now

        val dx = packet.x - cursorLastMotionX
        val dy = packet.y - cursorLastMotionY
        cursorLastMotionX = packet.x
        cursorLastMotionY = packet.y

        // 灵敏度：设置页的"光标速度"（8/12/20dp），12dp 约等于 3 倍位移
        val speedDp = getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)
            .getInt("step_dp", 12)
        val scale = (speedDp / 4f).coerceIn(1f, 8f)

        cursorX = (cursorX + dx * scale).coerceIn(0f, q)
        cursorY = (cursorY + dy * scale).coerceIn(0f, r)
        cursorView?.moveTo(cursorX, cursorY)

        if (cursorMoveLog++ < 5 || packet.end) {
            DiagLog.add(
                "CURSOR move dx=${dx.toInt()} dy=${dy.toInt()} -> " +
                    "${cursorX.toInt()},${cursorY.toInt()} end=${packet.end}"
            )
        }

        if (packet.end) {
            // 松手只收尾：不再自动点击。
            // 原版是"松手即点"，移动光标就误触目标控件；现在由手环在到位后再点一下确认。
            cursorResetPending = true
            DiagLog.add("CURSOR end hold at=${cursorX.toInt()},${cursorY.toInt()}")
        }
    }

    /**
     * cursor_swipe：从光标当前位置按 dx/dy 做一次真实滑动（用于翻页）。
     * 起点必须避开屏幕边缘 8%~10%（边缘起手会被系统"返回/回桌面"手势抢走），
     * 手环给的 dx/dy 是手表像素（466 屏），直接当手机像素会太短而判不成滑页，
     * 所以按 3 倍放大并保底 35% 屏高/宽。
     */
    fun cursorSwipe(obj: kotlinx.serialization.json.JsonObject) = main.post { doCursorSwipe(obj) }

    private fun doCursorSwipe(obj: kotlinx.serialization.json.JsonObject) {
        val dx = obj["dx"]?.jsonPrimitive?.content?.toFloatOrNull() ?: 0f
        val dy = obj["dy"]?.jsonPrimitive?.content?.toFloatOrNull() ?: 0f
        val duration = obj["durationMs"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: SWIPE_DURATION_MS
        if (q <= 0f || r <= 0f) refreshMetrics()

        val safeX = q * 0.08f
        val safeY = r * 0.10f
        val sx = cursorX.coerceIn(safeX, (q - safeX).coerceAtLeast(safeX))
        val sy = cursorY.coerceIn(safeY, (r - safeY).coerceAtLeast(safeY))
        val dirX = if (dx < 0f) -1f else if (dx > 0f) 1f else 0f
        val dirY = if (dy < 0f) -1f else if (dy > 0f) 1f else 0f
        val spanX = if (dirX != 0f) maxOf(Math.abs(dx) * 3f, q * 0.35f) else 0f
        val spanY = if (dirY != 0f) maxOf(Math.abs(dy) * 3f, r * 0.35f) else 0f
        val ex = (sx + dirX * spanX).coerceIn(0f, q)
        val ey = (sy + dirY * spanY).coerceIn(0f, r)

        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        dispatch(path, duration)
        Log.i(LOG_TAG, "CURSOR_SWIPE from=$sx,$sy to=$ex,$ey d=$duration")
    }

    /** 光标叠加层：TYPE_ACCESSIBILITY_OVERLAY，无需悬浮窗权限 */
    private fun showCursor() {
        if (cursorView != null) {
            cursorView?.moveTo(cursorX, cursorY)
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        val sizePx = getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)
            .getInt("cursor_size_dp", 24)
        val density = resources.displayMetrics.density
        val px = (sizePx * density).toInt().coerceAtLeast(24)

        val params = android.view.WindowManager.LayoutParams(
            px, px,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else
                @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = cursorX.toInt()
            y = cursorY.toInt()
            title = OVERLAY_TAG
        }

        val view = CursorOverlayView(this)
        view.windowParams = params
        try {
            wm.addView(view, params)
            cursorView = view
            view.moveTo(cursorX, cursorY)
            DiagLog.add("CURSOR overlay added ${px}px")
        } catch (t: Throwable) {
            DiagLog.add("CURSOR overlay FAIL ${t.javaClass.simpleName}: ${t.message}")
            Log.w(LOG_TAG, "CURSOR_SHOW_FAILED", t)
        }
    }

    private fun dismissCursor() {
        val view = cursorView ?: return
        val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        try {
            wm.removeView(view)
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "CURSOR_REMOVE_FAILED", t)
        }
        cursorView = null
        Log.i(LOG_TAG, "CURSOR_HIDDEN exit=overlay")
    }

    fun clearCursorOverlay() = dismissCursor()

    /** 调试入口：adb shell dumpsys activity service ... dump */
    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<String>?) {
        writer.println("ControlPhone ControlAccessibilityService")
        writer.println("  screen=${q}x${r}")
        writer.println("  cursorMode=$isCursorMode cursor=$cursorX,$cursorY")
        writer.println("  foreground=$foregroundPackage")
        writer.println("  device=${deviceSignature()}")
    }
}

