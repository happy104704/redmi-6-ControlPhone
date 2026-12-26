package com.techbao.controlphone

/*
 * PhoneControlManager —— 手机端控制中枢（还原自 APK 中的 com.techbao.controlphone.a）
 *
 * 原始类名被 R8 重命名为单字母 `a`（并继承了 ContextWrapper），但它承担全部业务编排：
 *   1. 在 z() 中向 WearableBridge 注册 11 个 tag 的监听器；
 *   2. 在 f(svc, tag, payload) 中解析控制帧并把 34 个 action 分派给无障碍服务；
 *   3. 维护授权状态（license）、快捷应用配置、手环信息、手机电量；
 *   4. 把执行结果以日志 + 手环回执两条线反馈。
 *
 * 本文件按方法职责重组，字段名保留原意，未逐字节复刻 R8 混淆后的寄存器布局。
 */

import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.techbao.controlphone.cursor.PhoneCursorModeMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap

class PhoneControlManager(
    base: android.content.Context,
    private val bridge: WearableBridge,
    private val scope: CoroutineScope
) : ContextWrapper(base) {

    companion object {
        private const val LOG_TAG = "ControlService"

        /** 光标模式下"单击确认"的等待窗口：窗口内的第二次 tap 判为双击（手环自己的判定只有 300ms，太紧） */
        private const val CURSOR_DOUBLE_TAP_WINDOW_MS = 400L

        /** 手环 -> 手机 需要业务处理的 tag 全集（共 11 个，外加 3 个传输层 tag） */
        private val BIZ_TAGS = setOf(
            Tag.CONTROL,
            Tag.CURSOR_MODE_REQUEST,
            Tag.CURSOR_SETTINGS,
            Tag.WATCH_DIAGNOSTICS,
            Tag.WATCH_LIFECYCLE,
            Tag.PHONE_BATTERY_REQUEST,
            Tag.LICENSE_STATUS_REQUEST,
            Tag.SHORTCUT_CONFIG_REQUEST,
            Tag.SHORTCUT_ICON_REQUEST,
            Tag.GESTURE_CONFIG_REQUEST,
            Tag.DISCONNECT_ALERT_CONFIG,
            Tag.SCREEN_ON_CONFIG,
            Tag.WATCH_APP_INFO
        )
    }

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val main = Handler(Looper.getMainLooper())

    /** 当前绑定的无障碍服务实例（由 onServiceConnected 注入） */
    @Volatile
    var service: ControlAccessibilityService? = null

    /** 已处理过的 control seq，防止手环重发导致重复点击 */
    private val handledSeq = ConcurrentHashMap<Long, Long>()

    /** 最近一次执行结果，供 UI 与手环回执读取 */
    @Volatile
    var lastResult: String = ""

    private val shortcutRepo by lazy { ShortcutRepository(this) }

    /** 局域网多机接力（一台手环控制多台手机） */
    val lan by lazy { LanBridge(this, scope, bridge) }

    // ==================== 初始化 ====================

    init {
        registerListeners()
        // 本机被别的手机控制时，对端转来的帧按原路径进入本地业务分发
        lan.onInboundFrame = { path, raw ->
            if (path == WearableBridge.PATH_CURSOR) handleCursorFrame(raw) else dispatch(raw)
        }
        lan.start()
        // 切换控制目标后立刻把手环顶部那行刷成新机器的名字，别等手环下一次 9 秒轮询
        scope.launch {
            lan.target.collect {
                sendPhoneBattery()
                sendDeviceList()
            }
        }
        // 局域网里有人上线/下线时，主动把手环那页的清单刷新一遍（StateFlow 只在值变化时发）
        scope.launch {
            lan.peers.collect {
                sendDeviceList()
            }
        }
    }

    /** 对应原实现 a.z()：注册全部 tag 监听 */
    private fun registerListeners() {
        bridge.onFrame = { raw -> dispatch(raw) }
        bridge.onCursorFrame = { raw -> handleCursorFrame(raw) }
    }

    // ==================== 帧分发 ====================

    private fun dispatch(raw: String) {
        // 控制目标是别的手机时，整帧原样转发过去，本机不执行
        if (forwardToPeer(WearableBridge.PATH_CONTROL, raw)) return

        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrElse {
            Log.w(LOG_TAG, "Failed to parse message: $raw")
            return
        }
        val tag = obj["tag"]?.jsonPrimitive?.content ?: return
        Log.d(LOG_TAG, "RX tag=$tag")

        when (tag) {
            Tag.CONTROL -> handleControl(obj)
            Tag.CURSOR_MODE_REQUEST -> handleCursorModeRequest(obj)
            Tag.CURSOR_SETTINGS -> sendCursorSettings()
            Tag.WATCH_DIAGNOSTICS -> handleWatchDiagnostics(obj)
            Tag.WATCH_LIFECYCLE -> handleWatchLifecycle(obj)
            Tag.PHONE_BATTERY_REQUEST -> sendPhoneBattery()
            Tag.DEVICE_LIST_REQUEST -> sendDeviceList()
            Tag.LICENSE_STATUS_REQUEST -> sendLicenseStatus()
            Tag.SHORTCUT_CONFIG_REQUEST -> handleShortcutConfigRequest(obj)
            Tag.SHORTCUT_ICON_REQUEST -> handleShortcutIconRequest(obj)
            Tag.GESTURE_CONFIG_REQUEST -> sendGestureConfig()
            Tag.DISCONNECT_ALERT_CONFIG -> handleDisconnectAlertConfig(obj)
            Tag.SCREEN_ON_CONFIG -> handleScreenOnConfig(obj)
            Tag.WATCH_APP_INFO -> handleWatchAppInfo(obj)
            // 手环上报手势执行结果（v1.11 只在开启手势映射时发），仅记录
            Tag.GESTURE_RESULT -> Log.d(LOG_TAG, "GESTURE_RESULT $obj")
            else -> if (tag !in BIZ_TAGS) Log.w(LOG_TAG, "unknown tag=$tag")
        }
    }

    // ==================== 局域网接力 ====================

    /**
     * 控制目标不是本机时把帧交给对端。
     * "切换到某台设备"这一帧必须留在本地处理，否则切过去就切不回来。
     */
    private fun forwardToPeer(path: String, raw: String): Boolean {
        if (!lan.isRemoteTarget()) return false
        if (raw.contains(Action.SWITCH_DEVICE)) return false
        // 手环「更多」页的设备清单与点选也必须在本机落地：转发给对端等于让对端去改本机的目标
        if (raw.contains(Action.SWITCH_TARGET)) return false
        if (raw.contains(Tag.DEVICE_LIST_REQUEST)) return false
        if (lan.sendToPeer(path, raw)) {
            Log.d(LOG_TAG, "FORWARD $path -> ${lan.targetLabel()} bytes=${raw.length}")
            return true
        }
        Log.w(LOG_TAG, "FORWARD failed, fallback to local (${lan.targetLabel()})")
        return false
    }

    /** 手环手势「切换控制设备」：本机 -> 各在线设备 -> 本机 */
    fun switchTargetFromWatch(): String {
        val label = lan.cycleTarget()
        report("已切换控制目标：$label")
        bridge.sendRaw(
            WearableBridge.PATH_CONTROL,
            """{"tag":"gesture_result","ok":true,"message":"已切换到 $label"}"""
        )
        return label
    }

    // ==================== control 主分发 ====================

    /**
     * 对应原实现 a.f(ControlAccessibilityService, tag, payload)。
     * 34 个 action 的执行入口：
     *   - 手势类（tap/double_tap/swipe_* / hold_*）→ svc 的 dispatchGesture 封装
     *   - 系统类（go_back/go_home/recents/lock_screen）→ performGlobalAction
     *   - 音量类（volume_up/down/toggle_mute）→ AudioManager
     *   - 媒体类（media_*）→ AudioManager.dispatchMediaKeyEvent
     *   - 应用类（open_*）→ ComponentName 启动 + 后台弹窗拦截识别
     *   - 光标类（cursor_enter/exit/move/swipe/toggle_cursor）
     *   - 内容类（open_comments/speed_up/speed_down/seek_forward/seek_backward）
     */
    private fun handleControl(obj: JsonObject) {
        // 「切到某台」不需要无障碍：先把分支做掉，否则服务没开就永远切不动
        when (obj["action"]?.jsonPrimitive?.content) {
            Action.SWITCH_TARGET -> {
                val ip = obj["ip"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                lan.setTarget(ip)
                report("已切换控制目标：${lan.targetLabel()}")
                sendDeviceList()
                sendPhoneBattery()
                return
            }
            // 手环 ≤1.11.7 把这两个请求当 control action 发（tag 是 control），
            // 只按 tag 匹配会静默丢弃 → 手环那页永远"正在读取设备…"。
            // 这里两种写法都收，老版本手环配新 APK 也能出清单。
            Tag.DEVICE_LIST_REQUEST -> {
                sendDeviceList()
                sendPhoneBattery()
                return
            }
            Tag.PHONE_BATTERY_REQUEST -> {
                // 节电：手环每 5 秒问一次电量，这里至少间隔 4 秒才真正回一帧，
                // 也不会顺手再推一份设备清单（清单只在 peers 变化时推）。
                val now = System.currentTimeMillis()
                if (now - lastBatteryPushAt >= 4_000L) {
                    lastBatteryPushAt = now
                    sendPhoneBattery()
                }
                return
            }
        }

        val svc = service ?: run {
            report("无障碍服务未连接")
            return
        }

        val rawAction = obj["action"]?.jsonPrimitive?.content ?: return
        val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: 0L
        // 手环在 gesture 字段里带的是"手势槽位名"（double_tap / long_press / hold_up…），
        // 而 action 在 v1.11 是硬编码的：用户把双击改成"返回"，手环照样发 double_tap。
        // 所以映射只能在手机端落地：槽位名 -> 用户在 App 里配的动作。
        // 触控板模式下手环不带 gesture（tap/double_tap 那是"点确认"），不翻译。
        val gesture = obj["gesture"]?.jsonPrimitive?.longOrNull
        val slotKey = obj["gesture"]?.jsonPrimitive?.content
        val mapped = slotKey?.let { gestureMap()[it] }
        var action = mapped ?: rawAction
        // 触控板模式下手环只发 tap / double_tap（不带 gesture 槽位）：
        // 移动到位后松手不再自动点击，所以这里的 tap 就是"点一下确认"，
        // double_tap 则按用户在 App 里给"双击"配的动作执行（默认返回）。
        if (svc.isCursorMode) {
            if (rawAction == Action.DOUBLE_TAP) {
                action = gestureMap()["double_tap"] ?: Action.GO_BACK
            }
        }
        val motionSeq = obj["motionSeq"]?.jsonPrimitive?.longOrNull

        // 去重：同一 seq 只执行一次（手环 transport 重发会带来相同 seq）。
        // motion 流（带 motionRun）的 seq 是另一套单调递增空间，不能与 transport id
        // 混在同一个集合里比较，否则会把正常的手势误判成"重复"直接丢掉。
        val isMotion = obj["motionRun"] != null
        if (seq != 0L && !isMotion) {
            val seen = handledSeq.putIfAbsent(seq, SystemClock.elapsedRealtime())
            if (seen != null) {
                Log.d(LOG_TAG, "GESTURE raw=$action seq=$seq duplicated, skip")
                return
            }
            if (handledSeq.size > 256) handledSeq.clear()
        }

        Log.d(
            LOG_TAG,
            "GESTURE raw=$rawAction seq=$seq slot=${slotKey ?: "-"} mapped=$action gesture=${gesture ?: -1}"
        )

        // 原版这里用 licenseStatus.canControl 做拦截（未授权只放行"激活页"）。
        // 本地构建已删除授权体系，不再有任何拦截。

        when (action) {
            // ---------- 基础手势 ----------
            Action.TAP -> if (svc.isCursorMode) handleCursorTap(svc) else svc.tap()
            Action.DOUBLE_TAP -> svc.doubleTap()
            Action.SWIPE_UP -> svc.swipeByDirection(0f, -1f)
            Action.SWIPE_DOWN -> svc.swipeByDirection(0f, 1f)
            Action.SWIPE_LEFT -> svc.swipeByDirection(-1f, 0f)
            Action.SWIPE_RIGHT -> svc.swipeByDirection(1f, 0f)

            // ---------- 长按（用于 1.5x 倍速 / 评论区按住） ----------
            Action.HOLD_START -> svc.holdStart()
            Action.HOLD_END -> svc.holdEnd()

            // ---------- 系统导航 ----------
            Action.GO_BACK -> svc.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK, "返回")
            Action.GO_HOME -> svc.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME, "回到桌面")
            Action.RECENTS -> svc.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS, "最近任务")

            // ---------- 锁屏（先唤醒再上锁，需要 Android 9+） ----------
            Action.LOCK_SCREEN -> svc.lockScreen { ok, msg -> report(msg) }

            // ---------- 屏幕常亮 / 清屏 ----------
            Action.KEEP_SCREEN_ON -> svc.keepScreenOn(true)
            Action.CLEAN_SCREEN -> {
                svc.clearCursorOverlay()
                report("已执行")
            }

            // ---------- 音量 ----------
            Action.VOLUME_UP -> svc.adjustVolume(+1, "volume_up")
            Action.VOLUME_DOWN -> svc.adjustVolume(-1, "volume_down")
            Action.TOGGLE_MUTE -> svc.toggleMute()

            // ---------- 媒体 ----------
            Action.MEDIA_NEXT -> svc.mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT, "下一首")
            Action.MEDIA_PREVIOUS -> svc.mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS, "上一首")
            Action.MEDIA_PLAY_PAUSE -> svc.mediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "播放/暂停")

            // ---------- 快捷打开 ----------
            Action.OPEN_DOUYIN -> launch(Targets.DOUYIN)
            Action.OPEN_WECHAT -> launch(Targets.WECHAT)
            Action.OPEN_XIAOHONGSHU -> launch(Targets.XIAOHONGSHU)
            Action.OPEN_BILIBILI -> launch(Targets.BILIBILI)
            Action.OPEN_CUSTOM_APP -> {
                // 手环发的是 1-based 槽位号，手机本地 0-based
                val watchSlot = obj["slot"]?.jsonPrimitive?.intOrNull ?: 1
                val slot = watchSlot - 1
                val label = obj["label"]?.jsonPrimitive?.content ?: ""
                val requestId = obj["requestId"]?.jsonPrimitive?.longOrNull ?: -1L
                val cfg = shortcutRepo.find(slot)
                // 手环 quickOpen 页要求按 requestId 配对回执，不回就 10s 超时且不显示结果
                fun reply(ok: Boolean, message: String) {
                    if (requestId > 0) {
                        bridge.send(QuickOpenResult(requestId = requestId, slot = watchSlot, ok = ok, message = message))
                    }
                }
                if (cfg == null) {
                    report("快捷应用未设置")
                    reply(false, "快捷位 $watchSlot 未设置")
                } else {
                    val ok = launch(cfg.packageName, cfg.activityName)
                    reply(ok, if (ok) "已打开${label}" else "没能打开${label}")
                    if (!ok) report("快捷应用打开失败")
                }
            }

            // ---------- 内容操作 ----------
            Action.OPEN_COMMENTS -> {
                val pkg = svc.currentPackageName()
                if (pkg !in Targets.COMMENT_SUPPORTED) {
                    report("当前应用不支持打开评论")
                } else {
                    svc.openComments(pkg ?: "")
                }
            }
            Action.SPEED_UP -> svc.speedPanel(pkg = svc.currentPackageName(), up = true)
            Action.SPEED_DOWN -> svc.speedPanel(pkg = svc.currentPackageName(), up = false)
            Action.SEEK_FORWARD -> svc.seek(deltaMs = seekDeltaMs(+1))
            Action.SEEK_BACKWARD -> svc.seek(deltaMs = seekDeltaMs(-1))

            // ---------- 光标 ----------
            Action.CURSOR_ENTER -> {
                svc.enterCursorMode(gesture ?: 0L)
                // 必须带 requestSeq=手环这条帧的 seq，手环才认为切换完成
                sendCursorMode(true, seq.takeIf { it != 0L })
            }
            Action.CURSOR_EXIT -> {
                svc.exitCursorMode()
                sendCursorMode(false, seq.takeIf { it != 0L })
            }
            Action.CURSOR_MOVE -> svc.moveCursor(obj)
            Action.CURSOR_SWIPE -> svc.cursorSwipe(obj)
            Action.TOGGLE_CURSOR -> svc.toggleCursorMode { enabled ->
                sendCursorMode(enabled, seq.takeIf { it != 0L })
            }

            Action.NONE -> report("未执行操作")

            // ---------- 多机切换（本地扩展） ----------
            Action.SWITCH_DEVICE -> switchTargetFromWatch()

            else -> Log.w(LOG_TAG, "unknown action=$action")
        }
    }

    /** 打开应用，并识别"后台弹窗被拦截"这类国产 ROM 限制 */
    /**
     * 光标模式下的"点一下确认"。
     * 手环 handleTap 只在两次点击间隔 <300ms 时才发 double_tap，手表上双击通常 300~450ms，
     * 于是会被拆成两次 tap → 手机上只是点了两下，永远不会返回。
     * 这里在手机端补一个 400ms 窗口：窗口内第二次 tap 视为双击，取消第一次的单击并执行双击映射。
     */
    private fun handleCursorTap(svc: ControlAccessibilityService) {
        val now = SystemClock.uptimeMillis()
        cursorTapPending?.let { main.removeCallbacks(it); cursorTapPending = null }
        val gap = now - lastCursorTapAt
        if (lastCursorTapAt != 0L && gap < CURSOR_DOUBLE_TAP_WINDOW_MS) {
            lastCursorTapAt = 0L
            val mapped = gestureMap()["double_tap"] ?: Action.GO_BACK
            DiagLog.add("CURSOR double gap=${gap}ms -> $mapped")
            runCursorAction(mapped, svc)
            return
        }
        lastCursorTapAt = now
        val r = Runnable {
            cursorTapPending = null
            lastCursorTapAt = 0L
            svc.tap()
            DiagLog.add("CURSOR tap confirm")
        }
        cursorTapPending = r
        main.postDelayed(r, CURSOR_DOUBLE_TAP_WINDOW_MS)
    }

    private var cursorTapPending: Runnable? = null
    private var lastCursorTapAt = 0L

    /** 双击映射到的动作直接在这里落地（常用几项，其余回退为返回） */
    private fun runCursorAction(action: String, svc: ControlAccessibilityService) {
        when (action) {
            Action.GO_BACK -> svc.globalAction(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK, "返回"
            )
            Action.GO_HOME -> svc.globalAction(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME, "回到桌面"
            )
            Action.RECENTS -> svc.globalAction(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS, "最近任务"
            )
            Action.TAP -> svc.tap()
            Action.DOUBLE_TAP -> svc.doubleTap()
            else -> svc.globalAction(
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK, "返回"
            )
        }
    }

    private fun launch(pkg: String, activity: String? = null): Boolean {
        val svc = service ?: return false
        val ok = svc.launchApp(pkg, activity)
        if (!ok) return false
        // 原实现会延后 800ms 检查前台包名，判断是否被 ROM 拦截
        main.postDelayed({
            val fg = svc.currentPackageName()
            if (fg != null && fg != pkg && isMiuiLike()) {
                report("手机拦截了，请允许「后台弹出界面」")
            }
        }, 800)
        return true
    }

    private fun isMiuiLike(): Boolean {
        val mfr = android.os.Build.MANUFACTURER ?: ""
        val brand = android.os.Build.BRAND ?: ""
        return mfr.contains("Xiaomi", true) || brand.contains("Redmi", true) ||
            mfr.contains("HUAWEI", true) || brand.contains("HONOR", true)
    }

    // ==================== 光标通道 ====================

    private fun handleCursorFrame(raw: String) {
        // 光标通道同样跟随控制目标一起转发（远端模式下本机不动自己的光标）。
        // ack（motion_ack / transport_ack）已统一在 WearableBridge.handleIncoming 里
        // 于业务执行之前回出，这里不再重复回执，否则手环 acked 计数会被重复推进。
        if (forwardToPeer(WearableBridge.PATH_CURSOR, raw)) return
    }

    private fun handleCursorModeRequest(obj: JsonObject) {
        // 手环每秒会来问一次状态。这里必须回"本机维护的状态"，
        // 不能直接读 service.isCursorMode——服务实例偶尔重连时那个值会瞬间为 false，
        // 一回 false 手环就把 session 判为变更并 resetMotion，光标流被打断。
        val enabled = service != null && lastCursorEnabled
        sendCursorMode(enabled, obj["requestSeq"]?.jsonPrimitive?.longOrNull)
        val diag = obj["diagnostics"]?.jsonObject
        if (diag != null) Log.d(LOG_TAG, "WATCH_SAMPLE $diag")
    }

    /** 当前这轮光标会话的 id：手环按 session 划分 motion seq 空间，必须稳定 */
    private var cursorSessionId: Long = 0L
    private var lastCursorEnabled = false

    /**
     * 回手环 cursor_mode。
     * 手环 index.js 的读法（决定了这里每个字段的取值）：
     *   continuous = 1 === motionVersion      -> 光标的连续 motion 流开关，必须发 1
     *   canSwitch  = 1 === modeSwitchVersion  -> 是否支持"在表上切鼠标模式"，必须发 1
     *   replySeq   = typeof requestSeq === "number" ? requestSeq : -1
     *              -> 手环发 cursor_enter 后靠 replySeq === cursorSwitchSeq 确认切换完成，
     *                 不回 requestSeq 就会一直停在"切换中…"（看起来像没反应）
     */
    private fun sendCursorMode(enabled: Boolean, requestSeq: Long? = null) {
        if (cursorSessionId == 0L || (enabled && !lastCursorEnabled)) {
            cursorSessionId = System.currentTimeMillis()
        }
        lastCursorEnabled = enabled
        val msg = PhoneCursorModeMessage(
            enabled = enabled,
            session = cursorSessionId,
            requestSeq = requestSeq,
            tag = Tag.CURSOR_MODE,
            motionVersion = 1,           // 1 = 连续流式（手环这里把版本当布尔用）
            modeSwitchVersion = 1,       // 1 = 允许在表上切鼠标模式
            oneShotSwipe = false
        )
        bridge.send(msg)
    }

    /** 光标/滑动设置变化后推给手环（MainActivity 设置页调用，故不再 private） */
    fun sendCursorSettings() {
        val sp = getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)
        val body = "{" +
            "\"tag\":\"cursor_settings\"," +
            "\"swipe_distance_percent\":" + sp.getInt("swipe_distance_percent", 100) + "," +
            "\"cursor_size_dp\":" + sp.getInt("cursor_size_dp", 24) + "," +
            "\"step_dp\":" + sp.getInt("step_dp", 12) + "," +
            "\"test_system_volume_step\":" + sp.getBoolean("test_system_volume_step", false) +
            "}"
        bridge.sendRaw(WearableBridge.PATH_CONTROL, body)
    }

    // ==================== 状态类帧 ====================

    private fun handleWatchDiagnostics(obj: JsonObject) {
        val rx = obj["rxCount"]?.jsonPrimitive?.longOrNull ?: 0
        Log.d(LOG_TAG, "WATCH_SAMPLE rx=$rx link=${bridge.state.value}")
    }

    private fun handleWatchLifecycle(obj: JsonObject) {
        val event = obj["event"]?.jsonPrimitive?.content ?: ""
        val userExit = obj["userExit"]?.jsonPrimitive?.booleanOrNull ?: false
        Log.i(LOG_TAG, "WATCH_INSTANCE previous=$event userExit=$userExit")
        if (event == "foreground") {
            sendPhoneBattery()
            sendLicenseStatus()
        }
    }

    /** 上次真正回传电量的时间（节电：手环 5 秒一问，这里 4 秒内不重复发） */
    private var lastBatteryPushAt = 0L

    /**
     * 手机电量回传（含充电状态 + "这台是谁"）。
     * 手环顶部那行就是拿这两个字段拼出来的，所以切到别的手机后，
     * 名字和电量要一起换成那台机器的，否则用户看着"小米 78%"根本不知道在控谁。
     */
    fun sendPhoneBattery() {
        val targetIp = lan.target.value
        if (targetIp != null) {
            // 控制的是局域网里另一台手机：报它的名字 + 它的 IP + 它在握手时报过来的电量。
            // 电量未知时发 -1，手环只更新名字/IP，不把电量写成 0%。
            val peer = lan.peers.value.firstOrNull { it.ip == targetIp }
            val name = peer?.name ?: lan.targetLabel()
            val level = peer?.battery?.takeIf { it in 0..100 } ?: -1
            bridge.send(
                PhoneBatteryStatusMessage(Tag.PHONE_BATTERY, level, false, name.take(8), targetIp)
            )
            return
        }
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        bridge.send(
            PhoneBatteryStatusMessage(Tag.PHONE_BATTERY, level, charging, deviceLabel(), lan.localIp())
        )
    }

    /**
     * 给手环发「可切换的设备清单」：第一项是本机，后面是在线的局域网对端，
     * active 标出当前控制目标。手环「更多」页把它渲染成可点的行。
     */
    fun sendDeviceList() {
        val cur = lan.target.value
        val bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        val selfLevel = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val items = mutableListOf(
            DeviceListItem(
                name = deviceLabel(),
                ip = lan.localIp() ?: "",
                battery = selfLevel,
                active = cur == null
            )
        )
        lan.peers.value.forEach { peer ->
            items += DeviceListItem(
                name = peer.name.take(10),
                ip = peer.ip,
                battery = peer.battery,
                active = peer.ip == cur
            )
        }
        Log.d(LOG_TAG, "DEVICE_LIST n=${items.size} active=${lan.targetLabel()}")
        bridge.send(DeviceListMessage(Tag.DEVICE_LIST, items))
    }

    /**
     * 手环顶部"手机 78%"里的那个名字。
     * 优先用系统里的设备名（用户自己在设置里改过的），没有就用机型；截 8 字防止撑爆手环 466px 的布局。
     */
    private fun deviceLabel(): String {
        val custom = runCatching {
            android.provider.Settings.Global.getString(contentResolver, "device_name")
        }.getOrNull()?.trim()
        val raw = custom?.takeIf { it.isNotEmpty() }
            ?: android.os.Build.MODEL?.trim()?.takeIf { it.isNotEmpty() }
            ?: "手机"
        return raw.take(8)
    }

    /**
     * 授权状态回传：手环端的"更多/关于"页会按这组字段灰掉或亮起控制入口。
     * 本地构建没有授权体系，固定回 licensed + canControl=true，纯协议兼容用途，
     * 不含任何校验、设备码或联网判断。
     */
    fun sendLicenseStatus() {
        bridge.send(
            PhoneLicenseStatusMessage(
                tag = Tag.LICENSE_STATUS,
                state = "licensed",
                message = null,
                canControl = true,
                expiresAt = null
            )
        )
    }

    // ==================== 快捷应用 ====================

    /**
     * 下发用的快捷位列表。
     * 手机端本地是 0-based，手环 applyShortcutConfig 里做 Number(e.slot)||t+1，
     * 0 会被当成 falsy 改成 1，于是前两格都变成 slot=1 —— 所以这里统一转成 1-based，
     * 只发已配置的格子（手环对空列表显示"请先在手机端设置快捷应用"）。
     */
    private fun watchItems(): List<ShortcutSyncItem> =
        shortcutRepo.snapshot().filter { it.configured }.map { it.copy(slot = it.slot + 1) }

    private fun handleShortcutConfigRequest(obj: JsonObject) {
        bridge.send(ShortcutSyncMessage(Tag.SHORTCUT_SYNC, watchItems(), iconRequestVersion()))
        Log.d(LOG_TAG, "SHORTCUT_CONFIG sent items=${watchItems().size}")
    }

    private fun handleShortcutIconRequest(obj: JsonObject) {
        val watchSlot = obj["slot"]?.jsonPrimitive?.intOrNull ?: return
        val slot = watchSlot - 1
        val icon = shortcutRepo.iconBase64(slot) ?: return
        bridge.send(ShortcutIconMessage(Tag.SHORTCUT_ICON, watchSlot, shortcutRepo.iconKey(slot), icon))
    }

    /** 手环 requestNextIcon() 的判断是 if (1 !== iconRequestVersion) return，版本号被当布尔用，只能恒发 1 */
    private fun iconRequestVersion(): Int = 1

    /** 手机端修改快捷位后主动推送 */
    fun pushShortcuts() {
        bridge.send(ShortcutSyncMessage(Tag.SHORTCUT_SYNC, watchItems(), iconRequestVersion()))
        Log.d(LOG_TAG, "SHORTCUT_CONFIG pushed items=${watchItems().size}")
    }

    /** 首页快捷图标点击：直接打开该快捷位配置的应用（手环用 open_custom_app+slot 走同一路径） */
    fun openShortcut(slot: Int) {
        val cfg = shortcutRepo.find(slot) ?: run {
            report("快捷位 ${slot + 1} 未设置")
            return
        }
        launch(cfg.packageName, cfg.activityName)
    }

    /**
     * 下发手势映射表。
     * 结构对齐手环 index.js：{tag:"gesture_config", pressHold, items:{<slot>:{label, action}}}
     * （还原稿早期版本误写成 {map:{...}}，手环取不到 items.double_tap.label 会退回默认文案）
     */
    fun sendGestureConfig() {
        val map = gestureMap()
        val items = GestureSlot.ALL.associate { slot ->
            val action = map[slot.key] ?: slot.defaultAction
            slot.key to GestureActionItem(label = GestureCatalog.label(action), action = action)
        }
        bridge.send(GestureConfigMessage(items = items, pressHold = true))
        Log.d(LOG_TAG, "GESTURE_CONFIG sent slots=${items.size}")
    }

    /** 当前手势表（槽位 key -> action），缺省槽位在读取时用默认值补齐 */
    fun gestureMap(): Map<String, String> = runCatching {
        json.decodeFromString<Map<String, String>>(
            prefs().getString("gesture_map", "{}") ?: "{}"
        )
    }.getOrDefault(emptyMap())

    /** 设置页改某一手势的动作：落盘 + 立即下发 */
    fun setGestureAction(slotKey: String, action: String) {
        val map = gestureMap().toMutableMap()
        map[slotKey] = action
        prefs().edit().putString("gesture_map", json.encodeToString(map)).apply()
        sendGestureConfig()
    }

    // ==================== 设置页写入（本地立即生效） ====================

    private fun prefs() = getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)

    /** 手环鼠标模式：唤起/收起叠加层光标，并把新状态回给手环 */
    fun setCursorMode(enabled: Boolean) {
        service?.let { if (enabled) it.enterCursorMode(0L) else it.exitCursorMode() }
        prefs().edit().putBoolean("cursor_mode_enabled", enabled).apply()
        sendCursorMode(enabled)
    }

    /**
     * 手环端两项设置（与手环同步）：屏幕常亮 / 断开震动提醒。
     * 手环 addListener 同名 tag（screen_on_config / disconnect_alert_config），
     * 所以手机端改完把同一帧发过去，手环侧开关跟着变。
     */
    fun setWatchToggle(key: String, enabled: Boolean) {
        when (key) {
            "screen_on" -> {
                prefs().edit().putBoolean("keep_screen_on", enabled).apply()
                bridge.send(ScreenOnConfig(enabled = enabled, pending = false))
            }
            "disconnect_alert" -> {
                prefs().edit().putBoolean("disconnect_vibration", enabled).apply()
                bridge.send(DisconnectAlertConfig(enabled = enabled, pending = false))
            }
        }
    }

    /** 评论区滚动速度（1 更慢 / 2 标准 / 3 快速），换算成 seek 步长 */
    private fun seekDeltaMs(sign: Int): Long {
        val base = when (prefs().getInt("comment_scroll_speed", 2)) {
            3 -> 15_000L
            1 -> 5_000L
            else -> 10_000L
        }
        return if (sign >= 0) base else -base
    }

    // ==================== 手环设置 ====================

    private fun handleDisconnectAlertConfig(obj: JsonObject) {
        val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
        getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)
            .edit().putBoolean("disconnect_vibration", enabled).apply()
        Log.d(LOG_TAG, "DISCONNECT_ALERT_CONFIG sent=true enabled=$enabled")
    }

    private fun handleScreenOnConfig(obj: JsonObject) {
        val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
        getSharedPreferences(ShortcutRepository.PREF_CURSOR, MODE_PRIVATE)
            .edit().putBoolean("keep_screen_on", enabled).apply()
        Log.d(LOG_TAG, "SCREEN_ON_CONFIG sent=true enabled=$enabled")
    }

    private fun handleWatchAppInfo(obj: JsonObject) {
        val info = runCatching {
            json.decodeFromJsonElement(WatchAppInfoMessage.serializer(), obj)
        }.getOrNull() ?: return
        // 原版这里会拿 info 去 license.techbao.net 比对远端版本、提示更新。
        // 本地构建只记录日志，不做任何比较（避免联网）。
        Log.i(LOG_TAG, "WATCH_APP_INFO ${info.versionName}/${info.versionCode} battery=${info.batteryLevel}")
    }

    // ==================== 反馈 ====================-

    private fun report(message: String) {
        lastResult = message
        Log.i(LOG_TAG, "RESULT $message")
    }
}

